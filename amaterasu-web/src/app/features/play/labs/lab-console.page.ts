import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { RouterLink } from '@angular/router';
import { firstValueFrom } from 'rxjs';
import { CrumbsService } from '../../../core/crumbs.service';
import { errorMessage } from '../../../core/http-error';
import { AuditService } from '../../../core/services/audit.service';
import { LabTrackersStore } from '../../../core/stores/lab-trackers.store';
import { SessionStore } from '../../../core/stores/session.store';
import { ServerType } from '../../../enums/server-type.enum';
import { LabStatus } from '../../../enums/lab-status.enum';
import { DockerServiceInfo } from '../../../models/lab/docker-service-info.model';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { ProxmoxVM } from '../../../models/lab/proxmox-vm.model';
import { ago } from '../../../shared/format';
import { StatusTone, labStateMeta } from '../../../shared/lab-status';
import { ToastService } from '../../../shared/services/toast.service';
import { EmptyStateComponent } from '../../../shared/ui/empty-state.component';
import { IconComponent } from '../../../shared/ui/icon.component';
import { MonoIdComponent } from '../../../shared/ui/mono-id.component';
import { SkeletonComponent } from '../../../shared/ui/skeleton.component';
import { StatusBadgeComponent } from '../../../shared/ui/status-badge.component';
import { ActivityLine, activityLine } from '../data/activity';
import { LabChallenge } from '../data/play.models';
import { PlayApiService } from '../data/play-api.service';
import { RoomPlayStore } from '../rooms/room-play.store';
import { LabLink, labConsoleLink } from './lab-address';
import { CopyLifetimeComponent } from './copy-lifetime.component';
import { LabAccessComponent } from './lab-access.component';
import { LabActionsService } from './lab-actions.service';
import { LabFilesComponent } from './lab-files.component';
import { LabLogsComponent } from './lab-logs.component';
import { followFetched, trackerInLab, updateInLab } from './live-tracker';
import { ServiceTerminalComponent } from './service-terminal.component';
import {
  allowedActions, bastionOf, changedAgo, hasContainers, hasVms, isRunningState, labActions, labTypeLabel, loginUser, mayOpenConsole, pauseHelp, plainTypeLabel, serviceName, stopWarning, vmLook,
} from './lab-view';

type Tab = 'units' | 'terminal' | 'logs' | 'files' | 'activity';

/**
 * One environment copy: its services or VMs and how to get in. Admins and facilitators also get logs,
 * files and the lifecycle actions; admins the activity. Shown inside its lab as Details, for the copy
 * in ?copy= or else the viewer's own; a copy no lab runs gets it as a page of its own.
 */
@Component({
  selector: 'app-lab-console-page',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [RouterLink, IconComponent, MonoIdComponent, StatusBadgeComponent, EmptyStateComponent, SkeletonComponent,
    LabLogsComponent, LabFilesComponent, LabAccessComponent, ServiceTerminalComponent, CopyLifetimeComponent],
  templateUrl: './lab-console.page.html',
  styleUrl: './lab-console.page.scss',
  host: { class: 'content' },
})
export class LabConsolePage {
  private readonly store = inject(LabTrackersStore);
  private readonly api = inject(PlayApiService);
  private readonly audit = inject(AuditService);
  private readonly actions = inject(LabActionsService);
  private readonly toast = inject(ToastService);
  private readonly crumbs = inject(CrumbsService);
  protected readonly session = inject(SessionStore);
  /** The lab around this page; null on the standalone page. */
  private readonly lab = inject(RoomPlayStore, { optional: true });

  /** Set on the standalone page. */
  readonly trackerId = input<string>();
  /** Inside a lab: the copy to show, when not the viewer's own. */
  readonly copy = input<string>();

  protected readonly labId = computed(() => this.lab?.roomId() ?? null);
  protected readonly id = computed(() => this.trackerId() ?? this.copy() ?? this.lab?.overview()?.environment?.trackerId ?? null);
  /** Inside a lab whose environment has no copy for the viewer yet. */
  protected readonly noCopy = computed(() => !!this.lab?.overview() && !this.id());

  /** Loaded directly when neither the user's copies nor the lab hold it; kept live from the socket. */
  private readonly fetched = signal<LabTracker | null>(null);
  protected readonly loadError = signal('');
  protected readonly tracker = computed(() => {
    const id = this.id();
    if (!id) return null;
    const fetched = this.fetched();
    return this.store.byId().get(id) ?? trackerInLab(this.lab, id) ?? (fetched?.id === id ? fetched : null);
  });

  protected readonly tab = signal<Tab>('units');
  protected readonly logService = signal('all');
  protected readonly refreshing = signal(false);
  protected readonly activity = signal<ActivityLine[] | null>(null);
  /** Challenges that use this lab; null while loading. */
  protected readonly usedBy = signal<LabChallenge[] | null>(null);

  protected readonly state = computed(() => {
    const tracker = this.tracker();
    return tracker ? this.store.displayState()(tracker) : LabStatus.NONE;
  });
  protected readonly can = computed(() => {
    const tracker = this.tracker();
    return tracker ? allowedActions(labActions(tracker, this.state()), this.session.canRun(), this.session.isAdmin()) : null;
  });
  /** The copy has VMs, containers, or both (a mixed lab). */
  protected readonly machines = computed(() => hasVms(this.tracker()?.labStarted));
  protected readonly containers = computed(() => hasContainers(this.tracker()?.labStarted));
  protected readonly typeLabel = computed(() =>
    (this.session.canRun() ? labTypeLabel : plainTypeLabel)(this.tracker()?.labStarted));
  protected readonly since = computed(() => (this.tracker() ? changedAgo(this.tracker()!) : ''));
  protected readonly services = computed(() => this.tracker()?.services ?? []);
  protected readonly vms = computed(() => this.tracker()?.vms ?? []);
  /** Staff always; players unless the copy is shared and its environment keeps the consoles to staff. */
  protected readonly consoles = computed(() =>
    mayOpenConsole(this.tracker(), this.lab?.overview()?.environment?.canControl ?? this.session.canRun()));
  protected readonly bastion = computed(() => bastionOf(this.tracker()));
  /** The SSH block or VM login while the copy runs. */
  protected readonly showAccess = computed(() => isRunningState(this.state())
    && (!!this.bastion() || !!loginUser(this.tracker())));
  /**
   * Services a terminal can open in: on an agent host while the copy runs, every running service for those who
   * run the lab, the bastion for everyone else.
   */
  protected readonly terminalServices = computed(() => {
    const tracker = this.tracker();
    if (!tracker || !this.containers() || this.connection() !== 'agent' || !isRunningState(this.state())) return [];
    const running = this.services().filter(service => service.state === 'running').map(service => serviceName(tracker, service));
    if (this.session.canRun()) return running;
    const bastion = tracker.dockerBastion?.name;
    return bastion && running.includes(bastion) ? [bastion] : [];
  });
  protected readonly terminalService = signal<string | null>(null);
  /** The terminal stays open once shown, hidden while another tab is. */
  protected readonly terminalKept = signal(false);
  /** The service the terminal tab shows: the one picked, else the bastion, else the first. */
  protected readonly terminalTarget = computed(() => {
    const services = this.terminalServices();
    const picked = this.terminalService();
    if (picked && services.includes(picked)) return picked;
    const bastion = this.tracker()?.dockerBastion?.name;
    return bastion && services.includes(bastion) ? bastion : services[0] ?? null;
  });
  protected readonly unitCount = computed(() => (this.machines() ? this.vms().length : 0) + (this.containers() ? this.services().length : 0));
  protected readonly unitsLabel = computed(() => (this.machines() && this.containers() ? 'Machines' : this.machines() ? 'VMs' : 'Services'));
  protected readonly serviceNames = computed(() => {
    const tracker = this.tracker();
    return tracker ? this.services().map(service => serviceName(tracker, service)) : [];
  });
  protected readonly server = computed(() => this.tracker()?.remoteServer);
  protected readonly serverOnline = computed(() => this.server()?.remoteServerStats?.status === LabStatus.ACTIVE);
  protected readonly pauseHelp = computed(() => (this.tracker() ? pauseHelp(this.tracker()!) : ''));
  protected readonly stopHelp = computed(() => (this.tracker() ? stopWarning(this.tracker()!) : ''));
  protected readonly ago = ago;

  constructor() {
    followFetched(this.fetched);
    effect(() => {
      const id = this.id();
      if (id) untracked(() => this.load(id));
    });
    // Inside a lab, the lab page sets the breadcrumb
    effect(() => {
      const name = this.tracker()?.labStarted?.name;
      if (name && !this.lab) {
        untracked(() => this.crumbs.set([{ label: 'Labs', link: '/labs' }, { label: name }, { label: 'Environment' }]));
      }
    });
    effect(() => {
      const labId = this.tracker()?.labStarted?.id;
      if (labId) untracked(() => this.loadChallenges(labId));
    });
    effect(() => {
      if (this.tab() === 'terminal') untracked(() => this.terminalKept.set(true));
    });
    effect(() => {
      if (this.tab() === 'activity' && this.session.isAdmin()) {
        untracked(() => this.loadActivity());
      }
    });
  }

  private async load(id: string): Promise<void> {
    this.loadError.set('');
    if (this.tracker()) {
      return;
    }
    try {
      this.fetched.set(await firstValueFrom(this.api.tracker(id)));
    } catch (error) {
      this.loadError.set(errorMessage(error) ?? 'This lab could not be loaded.');
    }
  }

  private loadedChallengesFor: string | null = null;

  private async loadChallenges(labId: string): Promise<void> {
    if (this.loadedChallengesFor === labId) return;
    this.loadedChallengesFor = labId;
    this.usedBy.set(null);
    try {
      const challenges = await firstValueFrom(this.api.challengesForLab(labId));
      if (this.loadedChallengesFor === labId) this.usedBy.set(challenges);
    } catch {
      if (this.loadedChallengesFor === labId) this.usedBy.set([]);
    }
  }

  private async loadActivity(): Promise<void> {
    try {
      const page = await firstValueFrom(this.audit.list({ targetType: 'LAB_TRACKER', targetId: this.id() ?? undefined, size: 50 }));
      this.activity.set((page.content ?? []).map(activityLine));
    } catch {
      this.activity.set([]);
    }
  }

  protected consoleLink(vmid: number | string | undefined): LabLink {
    const id = this.id()!;
    const labId = this.labId();
    return labId ? labConsoleLink(labId, vmid, id) : { commands: ['/environments', id, 'console', vmid], queryParams: {} };
  }

  protected serviceTone(service: DockerServiceInfo): StatusTone {
    if (service.state === 'running' && service.health === 'unhealthy') return 'bad';
    if (service.state === 'running' && service.health === 'starting') return 'work';
    switch (service.state) {
      case 'running': return 'active';
      case 'paused': return 'paused';
      case 'restarting': case 'created': return 'work';
      case 'exited': case 'dead': return 'bad';
      default: return 'off';
    }
  }

  /** "running", or "running · unhealthy" when its health check says so. */
  protected serviceLabel(service: DockerServiceInfo): string {
    return service.health && service.state === 'running' ? `${service.state} · ${service.health}` : service.state;
  }

  /** "agent" or "SSH" for the server a copy's containers run on (a mixed copy's Docker host). */
  protected readonly connection = computed(() => {
    const tracker = this.tracker();
    const server = tracker?.peerServer ?? this.server();
    if (!server || server.serverType !== ServerType.DOCKER_HOST) return '';
    return server.dockerConnection === 'AGENT' ? 'agent' : 'SSH';
  });

  protected vmTone(vm: ProxmoxVM): StatusTone {
    return vmLook(vm).tone;
  }

  protected vmLabel(vm: ProxmoxVM): string {
    return vmLook(vm).label;
  }

  protected cpuPct(vm: ProxmoxVM): number {
    return Math.round((vm.cpu ?? 0) * 100);
  }

  protected memPct(vm: ProxmoxVM): number {
    return vm.maxmem ? Math.round(((vm.mem ?? 0) / vm.maxmem) * 100) : 0;
  }

  protected gib(bytes: number | undefined): string {
    return `${((bytes ?? 0) / 1024 ** 3).toFixed(1)} GB`;
  }

  protected list(values: string[] | undefined): string {
    return values?.length ? values.join(', ') : '-';
  }

  protected openTerminal(service: string): void {
    this.terminalService.set(service);
    this.tab.set('terminal');
  }

  protected showLogs(service: string): void {
    this.logService.set(service);
    this.tab.set('logs');
  }

  protected applyExtended(updated: LabTracker): void {
    if (updated.id && this.store.byId().has(updated.id)) {
      this.store.upsert(updated);
    } else if (!updateInLab(this.lab, updated)) {
      this.fetched.set(updated);
    }
  }

  protected async refresh(): Promise<void> {
    const tracker = this.tracker();
    if (!tracker?.id) return;
    this.refreshing.set(true);
    try {
      this.applyExtended(await firstValueFrom(this.api.refreshTracker(tracker.id)));
    } catch (error) {
      this.toast.error('Status could not be refreshed', error);
    } finally {
      this.refreshing.set(false);
    }
  }

  protected resume(): void {
    this.actions.resume(this.tracker()!);
  }

  protected pause(): void {
    this.actions.pause(this.tracker()!);
  }

  protected stop(): void {
    this.actions.confirmStop(this.tracker()!);
  }

  protected restart(service: string): void {
    this.actions.restart(this.tracker()!, service);
  }

  protected meta = labStateMeta;
}
