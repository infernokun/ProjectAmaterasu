import { ChangeDetectionStrategy, Component, DestroyRef, ElementRef, computed, effect, inject, input, signal, untracked, viewChild } from '@angular/core';
import { Clipboard } from '@angular/cdk/clipboard';
import { RouterLink } from '@angular/router';
import { firstValueFrom } from 'rxjs';
import { CrumbsService } from '../../../core/crumbs.service';
import { errorMessage } from '../../../core/http-error';
import { LabTrackersStore } from '../../../core/stores/lab-trackers.store';
import { SessionStore } from '../../../core/stores/session.store';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { StatusTone } from '../../../shared/lab-status';
import { IconComponent } from '../../../shared/ui/icon.component';
import { StatusBadgeComponent } from '../../../shared/ui/status-badge.component';
import { PlayApiService } from '../data/play-api.service';
import { RoomPlayStore } from '../rooms/room-play.store';
import { LabLink, labConsoleLink, labDetailsLink } from './lab-address';
import { ConsoleService } from './console.service';
import { ConsoleState, SHARED_CONSOLE_STAFF_ONLY, disconnectReason, unavailableReason } from './console-state';
import { LabAccessComponent } from './lab-access.component';
import { hasVms, labTypeLabel, mayOpenConsole } from './lab-view';
import { followFetched, trackerInLab } from './live-tracker';
import { RFB_LOADER, RfbClient, typeText } from './novnc';

const STATE_LOOK: Record<ConsoleState, { tone: StatusTone; label: string }> = {
  connecting: { tone: 'work', label: 'Connecting' },
  connected: { tone: 'active', label: 'Connected' },
  disconnected: { tone: 'off', label: 'Disconnected' },
  unavailable: { tone: 'bad', label: 'Not available' },
};

/**
 * A browser console on one VM of a team's Proxmox lab, relayed through the API. Inside a lab it is for
 * the copy in ?copy= or else the viewer's own; a copy no lab runs gets it as a page of its own.
 */
@Component({
  selector: 'app-vm-console-page',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [RouterLink, IconComponent, StatusBadgeComponent, LabAccessComponent],
  templateUrl: './vm-console.page.html',
  styleUrl: './vm-console.page.scss',
  host: { class: 'content' },
})
export class VmConsolePage {
  private readonly trackers = inject(LabTrackersStore);
  private readonly api = inject(PlayApiService);
  private readonly consoles = inject(ConsoleService);
  private readonly loadRfb = inject(RFB_LOADER);
  private readonly crumbs = inject(CrumbsService);
  private readonly clipboard = inject(Clipboard);
  protected readonly session = inject(SessionStore);
  /** The lab around this page; null on the standalone page. */
  private readonly lab = inject(RoomPlayStore, { optional: true });

  /** Set on the standalone page. */
  readonly trackerId = input<string>();
  /** Inside a lab: the copy, when not the viewer's own. */
  readonly copy = input<string>();
  readonly vmid = input.required<string>();

  protected readonly labId = computed(() => this.lab?.roomId() ?? null);
  /** Null inside a lab until it loads, or while the viewer has no copy. */
  protected readonly id = computed(() => this.trackerId() ?? this.copy() ?? this.lab?.overview()?.environment?.trackerId ?? null);
  private readonly labLoaded = computed(() => !this.lab || !!this.lab.overview());

  private readonly fetched = signal<LabTracker | null>(null);
  protected readonly loadError = signal('');
  protected readonly tracker = computed(() => {
    const id = this.id();
    if (!id) return null;
    const fetched = this.fetched();
    return this.trackers.byId().get(id) ?? trackerInLab(this.lab, id) ?? (fetched?.id === id ? fetched : null);
  });
  /** Back to the copy's services and VMs. */
  protected readonly detailsLink = computed<LabLink>(() => {
    const labId = this.labId();
    const id = this.id() ?? '';
    return labId ? labDetailsLink(labId, this.copy() ?? null) : { commands: ['/environments', id], queryParams: {} };
  });
  protected readonly vms = computed(() => this.tracker()?.vms ?? []);
  protected readonly vm = computed(() => this.vms().find(machine => String(machine.vmid) === String(this.vmid())));
  private readonly vmRunning = computed(() => this.vm()?.status === 'running');
  protected readonly vmName = computed(() => this.vm()?.name ?? `VM ${this.vmid()}`);
  protected readonly typeLabel = computed(() => (!this.session.canRun() ? 'Virtual machine'
    : this.tracker() ? labTypeLabel(this.tracker()!.labStarted) : 'Proxmox VM'));
  protected readonly server = computed(() => this.tracker()?.remoteServer?.name ?? 'the node');

  protected readonly state = signal<ConsoleState>('connecting');
  protected readonly reason = signal('');
  protected readonly desktopName = signal('');
  /** The box for text to type into the VM is open. */
  protected readonly pasting = signal(false);
  /** What the VM put on its clipboard, when its console shares it. */
  protected readonly vmClipboard = signal('');
  protected readonly copied = signal(false);
  protected readonly look = computed(() => STATE_LOOK[this.state()]);

  private readonly screen = viewChild<ElementRef<HTMLDivElement>>('screen');
  private readonly frame = viewChild<ElementRef<HTMLDivElement>>('frame');
  private rfb: RfbClient | null = null;
  private attempt = 0;

  constructor() {
    followFetched(this.fetched);
    effect(() => {
      const trackerId = this.id();
      const vmid = this.vmid();
      if (!this.labLoaded()) return;
      untracked(() => (trackerId ? this.connect(trackerId, vmid)
        : this.unavailable(this.session.canRun() ? 'Your copy of this environment is not running. Start it from the environment bar first.'
          : "Your lab isn't running yet.")));
    });
    // A machine that was not running gets its console once it is
    effect(() => {
      const id = untracked(() => this.id());
      if (id && this.vmRunning() && untracked(() => this.state()) === 'unavailable') untracked(() => this.connect(id, this.vmid()));
    });
    // Inside a lab, the lab page sets the breadcrumb
    effect(() => {
      const tracker = this.tracker();
      const name = this.vmName();
      const lab = tracker?.labStarted?.name;
      if (tracker && lab && !this.lab) {
        untracked(() => this.crumbs.set([
          { label: 'Labs', link: '/labs' },
          { label: lab, link: ['/environments', tracker.id!] },
          { label: `${name} console` },
        ]));
      }
    });
    inject(DestroyRef).onDestroy(() => {
      this.attempt++;
      this.close();
    });
  }

  protected reconnect(): void {
    const id = this.id();
    if (id) this.connect(id, this.vmid(), true);
  }

  protected vmLink(vmid: number | string | undefined): LabLink {
    const labId = this.labId();
    return labId ? labConsoleLink(labId, vmid, this.copy() ?? null)
      : { commands: ['/environments', this.id() ?? '', 'console', vmid], queryParams: {} };
  }

  protected disconnect(): void {
    this.attempt++;
    this.close();
    this.state.set('disconnected');
    this.reason.set('You closed the console.');
  }

  protected ctrlAltDel(): void {
    this.rfb?.sendCtrlAltDel();
    this.rfb?.focus({ preventScroll: true });
  }

  /** Types the pasted text into the VM. */
  protected typeIn(event: Event, box: HTMLTextAreaElement): void {
    event.preventDefault();
    if (!this.rfb || !box.value) return;
    typeText(this.rfb, box.value);
    box.value = '';
    this.rfb.focus({ preventScroll: true });
  }

  protected copyOut(): void {
    if (this.clipboard.copy(this.vmClipboard())) {
      this.copied.set(true);
      setTimeout(() => this.copied.set(false), 1500);
    }
  }

  protected fullScreen(): void {
    this.frame()?.nativeElement.requestFullscreen?.().catch(() => undefined);
    this.rfb?.focus({ preventScroll: true });
  }

  /** `recheck` reads a copy fetched on its own again, in case an update was missed. */
  private async connect(trackerId: string, vmid: string, recheck = false): Promise<void> {
    const attempt = ++this.attempt;
    const current = () => attempt === this.attempt;
    this.close();
    this.state.set('connecting');
    this.reason.set('');
    this.desktopName.set('');
    this.vmClipboard.set('');

    const tracker = await this.ensureTracker(trackerId, recheck);
    if (!current()) return;
    if (!tracker) {
      return this.unavailable(this.loadError() || 'This lab could not be loaded.');
    }
    if (!hasVms(tracker.labStarted)) {
      return this.unavailable(this.session.canRun() ? 'Consoles are only for Proxmox VM labs. This lab runs containers.'
        : 'This lab has no console. Use Details to get in.');
    }
    if (!mayOpenConsole(tracker, this.lab?.overview()?.environment?.canControl ?? this.session.canRun())) {
      return this.unavailable(SHARED_CONSOLE_STAFF_ONLY);
    }
    if (!this.vm()) {
      return this.unavailable(`VM ${vmid} is not part of this lab.`);
    }
    if (this.vm()!.status && this.vm()!.status !== 'running') {
      return this.unavailable(this.session.canRun() ? `${this.vmName()} is ${this.vm()!.status}. Start or resume the lab first.`
        : "This machine isn't running right now.");
    }

    let Rfb;
    try {
      Rfb = await this.loadRfb();
    } catch {
      return current() ? this.unavailable('The console viewer could not be loaded. Reload the page and try again.') : undefined;
    }
    if (!current()) return;

    let session;
    try {
      session = await firstValueFrom(this.consoles.open(trackerId, vmid));
    } catch (error) {
      return current() ? this.unavailable(unavailableReason(error)) : undefined;
    }
    const target = this.screen()?.nativeElement;
    if (!current() || !target) return;

    let closed: { code: number; reason: string } | null = null;
    let security: string | null = null;
    const socket = this.consoles.connect(session.path);
    socket.addEventListener('close', event => (closed = { code: event.code, reason: event.reason }));

    const rfb = new Rfb(target, socket, { credentials: { password: session.password }, wsProtocols: ['binary'] });
    rfb.scaleViewport = true;
    rfb.resizeSession = false;
    rfb.focusOnClick = true;
    rfb.background = 'transparent';
    rfb.addEventListener('connect', () => {
      if (!current()) return;
      this.state.set('connected');
      rfb.focus({ preventScroll: true });
    });
    rfb.addEventListener('clipboard', event => {
      if (current()) this.vmClipboard.set((event as CustomEvent<{ text: string }>).detail?.text ?? '');
    });
    rfb.addEventListener('desktopname', event => this.desktopName.set((event as CustomEvent<{ name: string }>).detail?.name ?? ''));
    rfb.addEventListener('securityfailure', event => {
      const detail = (event as CustomEvent<{ status: number; reason?: string }>).detail;
      security = detail?.reason || 'authentication failed';
    });
    rfb.addEventListener('disconnect', event => {
      if (this.rfb === rfb) this.rfb = null;
      if (!current()) return;
      const clean = !!(event as CustomEvent<{ clean: boolean }>).detail?.clean;
      // The socket's close event can land just after noVNC's
      setTimeout(() => {
        if (!current()) return;
        this.state.set('disconnected');
        this.reason.set(disconnectReason(closed, clean, security));
      });
    });
    this.rfb = rfb;
  }

  private unavailable(reason: string): void {
    this.state.set('unavailable');
    this.reason.set(reason);
  }

  private close(): void {
    const rfb = this.rfb;
    this.rfb = null;
    try {
      rfb?.disconnect();
    } catch {
      // already closed
    }
  }

  private async ensureTracker(id: string, recheck: boolean): Promise<LabTracker | null> {
    const live = this.trackers.byId().get(id) ?? trackerInLab(this.lab, id);
    if (live) return live;
    if (!recheck && this.fetched()?.id === id) return this.fetched();
    try {
      const tracker = await firstValueFrom(this.api.tracker(id));
      this.fetched.set(tracker);
      return tracker;
    } catch (error) {
      this.loadError.set(errorMessage(error) ?? 'This lab could not be loaded.');
      return null;
    }
  }
}
