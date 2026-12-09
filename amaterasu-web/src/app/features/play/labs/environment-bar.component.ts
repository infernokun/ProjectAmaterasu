import { ChangeDetectionStrategy, Component, computed, inject, input, output, signal } from '@angular/core';
import { HttpErrorResponse } from '@angular/common/http';
import { RouterLink } from '@angular/router';
import { firstValueFrom } from 'rxjs';
import { errorMessage } from '../../../core/http-error';
import { ApiResponse } from '../../../models/api-response.model';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { IconComponent } from '../../../shared/ui/icon.component';
import { StatusBadgeComponent } from '../../../shared/ui/status-badge.component';
import { EnvironmentAction, PlayApiService } from '../data/play-api.service';
import { rebuildConfirm } from './copy-rebuild';
import { EnvironmentActionResult, EnvironmentCopy, EnvironmentStatus, EnvironmentView, WaitingPlayer } from '../data/play.models';
import { CopyLifetimeComponent } from './copy-lifetime.component';
import { ENVIRONMENT_STATUS_META, environmentStatus, trackerOf, withTrackerChange } from './environment-status';
import { LabAccessComponent } from './lab-access.component';
import { LabLink, consoleVm, labConsoleLink, labDetailsLink } from './lab-address';
import { bastionOf, isVm, loginUser, stopWarning } from './lab-view';
import { fitCell } from '../../admin/servers/availability';

type Action = EnvironmentAction;

/** A start, or the start half of a rebuild. */
const starting = (action: Action | undefined) => action === 'start' || action === 'rebuild';

export const NOT_RUNNING_NOTE = 'Not running yet: an admin starts this environment.';

/** 1st, 2nd, 3rd, 11th, 22nd. */
export function ordinal(n: number): string {
  const tens = n % 100;
  const suffix = tens >= 11 && tens <= 13 ? 'th' : ({ 1: 'st', 2: 'nd', 3: 'rd' } as Record<number, string>)[n % 10] ?? 'th';
  return `${n}${suffix}`;
}

/** The key a player's own copy is busy under; its requests name no target. */
const OWN = 'own';

/**
 * A lab's environment. Players see their copy's status and, while it runs, how to get in. Admins and
 * the lab's facilitators also get every copy with its own Start, Pause, Stop and Rebuild. In a lab that
 * gives each player their own copy, players start, pause, stop and rebuild theirs, or wait in line for one.
 */
@Component({
  selector: 'app-environment-bar',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [RouterLink, IconComponent, StatusBadgeComponent, LabAccessComponent, CopyLifetimeComponent],
  template: `
    <section class="card env stack" aria-label="Environment">
      <div class="row between head">
        <div class="row title">
          <div class="feed-ico"><app-icon [name]="vm() ? 'monitor' : 'compose'" /></div>
          <div class="stack tight">
            <div class="row tight-row">
              <strong>{{ environment().labName }}</strong>
              <app-status-badge [tone]="meta().tone" [label]="meta().label" />
              @if (status() === 'RUNNING') {
                <app-copy-lifetime [tracker]="tracker()" [allowExtend]="ownExtend()" (extended)="applyTracker($event)" />
              }
            </div>
            <span class="small muted">{{ modeLine() }}</span>
          </div>
        </div>
        <div class="row actions">
          @if (status() === 'RUNNING' && consoleLink(); as link) {
            <a class="btn primary" [routerLink]="link.commands" [queryParams]="link.queryParams"><app-icon name="terminal" />Open console</a>
          }
          @if (detailsLink(); as link) {
            <a class="btn ghost" [routerLink]="link.commands" [queryParams]="link.queryParams" title="Services, VMs and how to get in">Details</a>
          }
        </div>
      </div>
      @if (status() === 'RUNNING' && tracker(); as t) {
        @if (hasLogin()) {
          <app-lab-access [tracker]="t" [compact]="true" />
        }
      }
      @if (environment().ownCopy) {
        <div class="own stack tight" aria-label="Your copy">
          @if (environment().linePosition; as place) {
            <div class="banner line-wait" role="status" aria-atomic="true">
              <app-icon name="clock" size="sm" />
              <div class="stack tight">
                <strong>You are {{ ordinal(place) }} in line</strong>
                <span class="small dim">All {{ environment().copyLimit }} copies are in use. Your copy starts by itself when one frees up, and you get a notification.</span>
              </div>
              <button type="button" class="btn sm" [disabled]="!!busy()[own]" (click)="leaveLine()">
                @if (busy()[own]) {<app-icon name="spinner" size="sm" [spin]="true" />}Leave line</button>
            </div>
          } @else {
            <div class="row own-actions">
              @if (busy()[own]; as action) {
                <button type="button" class="btn sm" disabled><app-icon name="spinner" size="sm" [spin]="true" />{{ busyLabels[action] }}</button>
              } @else {
                @switch (status()) {
                  @case ('STARTING') {
                    <span class="small dim">Building your copy. This usually takes a minute or two.</span>
                  }
                  @case ('NOT_RUNNING') {
                    <button type="button" class="btn primary" (click)="actOwn('start')"><app-icon name="play" size="sm" />Start my copy</button>
                  }
                  @case ('FAILED') {
                    <button type="button" class="btn primary" (click)="actOwn('start')"><app-icon name="play" size="sm" />Start again</button>
                  }
                  @case ('PAUSED') {
                    <button type="button" class="btn primary" (click)="actOwn('start')"><app-icon name="play" size="sm" />Resume</button>
                  }
                  @case ('RUNNING') {
                    <button type="button" class="btn sm" (click)="actOwn('pause')"><app-icon name="pause" size="sm" />Pause</button>
                  }
                }
                @if (ownDeployed()) {
                  <button type="button" class="btn sm" (click)="rebuildOwn()" aria-label="Rebuild my copy"><app-icon name="refresh" size="sm" />Rebuild</button>
                  <button type="button" class="btn sm danger" (click)="stopOwn()"><app-icon name="stop" size="sm" />Stop</button>
                }
              }
              @if (capLine(); as cap) {
                <span class="small muted cap">{{ cap }}</span>
              }
            </div>
            @if (status() === 'PAUSED') {
              <div class="small dim note auto-paused" role="status"><app-icon name="clock" size="sm" />{{ tracker()?.autoPauseReason ? tracker()!.autoPauseReason + '. ' : '' }}Progress is kept; resume when you are back.</div>
            } @else if (status() === 'RUNNING' && idleNote(); as idle) {
              <div class="small dim">{{ idle }}</div>
            }
          }
        </div>
      } @else if (environment().mode === 'PER_PLAYER') {
        @if (environment().note) {
          <div class="small dim note" role="status"><app-icon name="alert" size="sm" />{{ environment().note }}</div>
        }
      } @else if (status() === 'RUNNING') {
      } @else if (status() === 'STARTING') {
        <div class="small dim">Building the environment. This usually takes a minute or two.</div>
      } @else if (status() === 'PAUSED' && tracker()?.autoPauseReason; as reason) {
        <div class="small dim note auto-paused" role="status"><app-icon name="clock" size="sm" />{{ reason }}. Progress is kept.{{ environment().canControl ? '' : ' An admin resumes it.' }}</div>
      } @else if (!environment().canControl) {
        <div class="small dim note" role="status"><app-icon name="clock" size="sm" />{{ environment().note || notRunning }}</div>
      } @else if (environment().note) {
        <div class="small dim">{{ environment().note }}</div>
      }

      @if (environment().canControl && copies().length) {
        <div class="copies stack tight" aria-label="Copies">
          <div class="row between copies-head">
            <span class="nav-label">{{ environment().mode === 'SHARED' ? 'Shared copy' : environment().mode === 'PER_PLAYER' ? 'Player copies' : 'Copies' }}</span>
            @if (environment().mode === 'PER_TEAM' && teamCopiesToStart().length) {
              <button type="button" class="btn sm" [disabled]="startingAll() || !!environment().cannotStart" (click)="startAll()">
                @if (startingAll()) {<app-icon name="spinner" size="sm" [spin]="true" />} @else {<app-icon name="play" size="sm" />}
                Start for every team</button>
            }
          </div>
          @if (runsOn().length) {
            <div class="row runs small" aria-label="Servers this environment can run on">
              <span class="muted">Can run on</span>
              @for (server of runsOn(); track server.serverId) {
                <span class="chip" [class]="'s-' + server.cell.tone" [title]="server.serverName + ': ' + server.cell.detail">
                  <app-icon [name]="server.ready ? 'check' : 'close'" size="sm" />{{ server.serverName }}@if (!server.ready) {<span class="chip-note">· {{ server.cell.label }}</span>}</span>
              }
            </div>
          }
          @if (needsNewCopy()) {
            @if (environment().cannotStart; as why) {
              <div class="banner warn placement" role="status"><app-icon name="alert" size="sm" /><div>{{ why }}</div></div>
            } @else if (environment().startsOn; as server) {
              <div class="small dim placement" role="status"><app-icon name="server" size="sm" />New copies start on <strong class="mono">{{ server }}</strong></div>
            }
          }
          @for (copy of copies(); track copy.target) {
            <div class="row between copy" [attr.data-target]="copy.target">
              <div class="row tight-row copy-name">
                <strong>{{ copy.label }}</strong>
                @if (copy.target !== 'shared' && !copy.userId) {
                  <span class="small muted">{{ copy.members }} {{ copy.members === 1 ? 'member' : 'members' }}</span>
                }
                <app-status-badge [tone]="copyMeta(copy).tone" [label]="copyMeta(copy).label" />
                @if (copyTrackers().get(copy.target); as t) {
                  @if (copyStatus(copy) === 'RUNNING') {
                    <app-copy-lifetime [tracker]="t" [allowExtend]="true" (extended)="applyTracker($event)" />
                  } @else if (copyStatus(copy) === 'PAUSED' && t.autoPauseReason) {
                    <span class="small muted reason">{{ t.autoPauseReason }}</span>
                  }
                }
                @if (copy.server) {
                  <span class="small on" [class.down]="!copy.serverOnline">on <span class="mono">{{ copy.server }}</span>@if (!copy.serverOnline) { (offline)}</span>
                }
              </div>
              <div class="row copy-actions">
                @if (busy()[copy.target]; as action) {
                  <button type="button" class="btn sm" disabled><app-icon name="spinner" size="sm" [spin]="true" />{{ busyLabels[action] }}</button>
                } @else if (stranded(copy)) {
                  @if (copy.freshOn) {
                    <button type="button" class="btn sm primary" (click)="startFresh(copy)"><app-icon name="play" size="sm" />Start fresh on {{ copy.freshOn }}</button>
                  } @else {
                    <button type="button" class="btn sm" disabled [attr.title]="copy.server + ' is offline and no other server can run this'"><app-icon name="play" size="sm" />Start</button>
                  }
                } @else {
                  @switch (copyStatus(copy)) {
                    @case ('NOT_RUNNING') {
                      <button type="button" class="btn sm primary" [disabled]="!!environment().cannotStart"
                              [attr.title]="environment().cannotStart || null" (click)="act(copy, 'start')"><app-icon name="play" size="sm" />Start</button>
                    }
                    @case ('FAILED') {
                      <button type="button" class="btn sm primary" [disabled]="!copy.server && !!environment().cannotStart"
                              [attr.title]="copy.server ? null : environment().cannotStart || null" (click)="act(copy, 'start')"><app-icon name="play" size="sm" />{{ copy.server ? 'Start again' : 'Start a fresh copy' }}</button>
                    }
                    @case ('PAUSED') {
                      <button type="button" class="btn sm primary" (click)="act(copy, 'start')"><app-icon name="play" size="sm" />Resume</button>
                    }
                    @case ('RUNNING') {
                      <button type="button" class="btn sm" (click)="act(copy, 'pause')"><app-icon name="pause" size="sm" />Pause</button>
                    }
                  }
                  @if (copyStatus(copy) === 'RUNNING' || copyStatus(copy) === 'PAUSED') {
                    <button type="button" class="btn sm danger" (click)="stop(copy)"><app-icon name="stop" size="sm" />Stop</button>
                  }
                  @if (copy.server && copyStatus(copy) !== 'NOT_RUNNING') {
                    <button type="button" class="btn sm" (click)="rebuild(copy)" [attr.aria-label]="'Rebuild ' + copy.label">
                      <app-icon name="refresh" size="sm" />Rebuild</button>
                  }
                  @if (copy.trackerId && copyStatus(copy) !== 'NOT_RUNNING') {
                    <a class="btn sm ghost" [routerLink]="['/labs', labId(), 'details']" [queryParams]="{ copy: copy.trackerId }"
                       [attr.aria-label]="'Details of ' + copy.label">Details</a>
                  }
                }
              </div>
            </div>
          }
          @if (waiting().length) {
            <div class="line stack tight" aria-label="Waiting line">
              <span class="nav-label">Waiting · {{ waiting().length }}</span>
              <ol class="line-list">
                @for (wait of waiting(); track wait.userId) {
                  <li class="row between copy">
                    <span><strong>{{ wait.username }}</strong></span>
                    <button type="button" class="btn sm ghost" [disabled]="!!busy()['line:' + wait.userId]"
                            (click)="takeOutOfLine(wait)" [attr.aria-label]="'Take ' + wait.username + ' out of the line'">Take out</button>
                  </li>
                }
              </ol>
            </div>
          }
        </div>
      } @else if (environment().canControl && waiting().length) {
        <div class="small muted">{{ waiting().length }} waiting for a copy</div>
      }
    </section>
  `,
  styles: `
    :host { display: block; }
    .head { gap: 12px; align-items: flex-start; }
    .title { gap: 12px; flex-wrap: nowrap; align-items: center; }
    .tight-row { gap: 8px; align-items: center; }
    .actions, .copy-actions { gap: 8px; }
    .note { display: flex; gap: 6px; align-items: center; }
    .placement { display: flex; gap: 6px; align-items: center; }
    .runs { gap: 6px; flex-wrap: wrap; align-items: center; }
    .chip-note { font-weight: 500; opacity: .85; }
    .on { color: var(--text-3); }
    .on.down { color: var(--bad); }
    .copies { border-top: 1px solid var(--border); padding-top: 10px; }
    .copy { gap: 8px; padding: 4px 0; }
    .copy-name { flex-wrap: wrap; }
    .own-actions { gap: 8px; align-items: center; flex-wrap: wrap; }
    .cap { margin-left: auto; }
    .line-wait { display: flex; gap: 10px; align-items: flex-start; }
    .line-wait > .stack { flex: 1; min-width: 0; }
    .line { border-top: 1px dashed var(--border); padding-top: 8px; }
    .line-list { margin: 0; padding-left: 1.4em; }
    @media (max-width: 560px) {
      .line-wait { flex-wrap: wrap; }
      .cap { margin-left: 0; flex-basis: 100%; }
    }
  `,
})
export class EnvironmentBarComponent {
  private readonly api = inject(PlayApiService);
  private readonly confirm = inject(ConfirmService);
  private readonly toast = inject(ToastService);

  readonly labId = input.required<string>();
  readonly environment = input.required<EnvironmentView>();
  readonly changed = output<EnvironmentView>();

  protected readonly notRunning = NOT_RUNNING_NOTE;
  protected readonly own = OWN;
  protected readonly ordinal = ordinal;
  protected readonly busyLabels: Record<Action, string> = { start: 'Starting', pause: 'Pausing', stop: 'Stopping', rebuild: 'Rebuilding' };
  /** Requests in flight, by copy target. */
  protected readonly busy = signal<Record<string, Action>>({});
  protected readonly startingAll = signal(false);

  protected readonly tracker = computed(() => trackerOf(this.environment()));
  protected readonly copies = computed<EnvironmentCopy[]>(() => this.environment().copies ?? []);
  protected readonly copyTrackers = computed(() => new Map(this.copies()
    .map(copy => [copy.target, copy.tracker ? new LabTracker(copy.tracker) : null] as const)));
  /** Players extend their team's or the solo copy; a shared copy only those who run the lab. */
  protected readonly ownExtend = computed(() => this.environment().mode !== 'SHARED' || this.environment().canControl);
  /** The viewer's own copy among the copies; the shared one in a shared lab. */
  private readonly ownTarget = computed(() => {
    const environment = this.environment();
    if (environment.mode === 'SHARED') return 'shared';
    if (environment.ownCopy && this.busy()[OWN]) return OWN;
    return this.copies().find(copy => copy.trackerId && copy.trackerId === environment.trackerId)?.target ?? null;
  });
  protected readonly status = computed(() => {
    const own = this.ownTarget();
    return environmentStatus(this.tracker(), own && starting(this.busy()[own]) ? 'STARTING' : null);
  });
  protected readonly meta = computed(() => ENVIRONMENT_STATUS_META[this.status()]);
  protected readonly vm = computed(() => this.environment().labType === 'VIRTUAL_MACHINE');
  /** A copy with nothing deployed starts where new copies do, so that is worth saying. */
  protected readonly needsNewCopy = computed(() => this.copies()
    .some(copy => !copy.server && ['NOT_RUNNING', 'FAILED'].includes(this.copyStatus(copy))));
  /** Servers of the environment's kind and whether it can start on each; ready ones first. */
  protected readonly runsOn = computed(() => (this.environment().servers ?? [])
    .flatMap(server => server.environments.filter(fit => fit.fit !== 'WRONG_TYPE').map(fit => ({
      serverId: server.serverId, serverName: server.serverName, ready: fit.fit === 'READY' && !server.noNewLabs,
      cell: fitCell(fit, server),
    })))
    .sort((a, b) => Number(b.ready) - Number(a.ready) || a.serverName.localeCompare(b.serverName)));
  protected readonly teamCopiesToStart = computed(() => this.copies()
    .filter(copy => copy.target.startsWith('team:') && this.copyStatus(copy) === 'NOT_RUNNING'));

  protected readonly waiting = computed(() => this.environment().line ?? []);
  /** "3 of 6 copies running", for a per-player lab with a limit. */
  protected readonly capLine = computed(() => {
    const environment = this.environment();
    return environment.mode === 'PER_PLAYER' && environment.copyLimit
      ? `${environment.copiesRunning} of ${environment.copyLimit} copies running` : null;
  });
  /** A player's copy has something deployed: it can be rebuilt or stopped. */
  protected readonly ownDeployed = computed(() => ['RUNNING', 'PAUSED'].includes(this.status()) && !!this.tracker()?.remoteServer);
  protected readonly idleNote = computed(() => {
    const minutes = this.tracker()?.idlePauseMinutes;
    return minutes ? `It pauses after ${minutes} minutes without answers, console use or an SSH session; progress is kept.` : null;
  });

  protected readonly modeLine = computed(() => {
    const environment = this.environment();
    const label = environment.copyLabel ?? (environment.mode === 'SHARED' ? 'Shared copy' : null);
    if (environment.mode === 'SHARED') return `${label} · one copy for everyone in this lab`;
    if (environment.mode === 'PER_PLAYER') {
      const cap = this.capLine();
      return `${environment.ownCopy ? 'Your copy · ' : ''}each player gets their own copy${cap ? ` · ${cap}` : ''}`;
    }
    const others = environment.copiesRunning - (this.status() === 'RUNNING' ? 1 : 0);
    const rest = `each team gets its own copy${others > 0 ? ` · ${others} other ${others === 1 ? 'copy' : 'copies'} running` : ''}`;
    return label ? `${label} · ${rest}` : rest.charAt(0).toUpperCase() + rest.slice(1);
  });

  protected readonly hasLogin = computed(() => !!bastionOf(this.tracker()) || !!loginUser(this.tracker()));

  /** A VM lab opens its console; a container lab its services. */
  protected readonly consoleLink = computed<LabLink | null>(() => {
    const tracker = this.tracker();
    if (!tracker?.id) return null;
    if (!isVm(tracker.labStarted)) return labDetailsLink(this.labId());
    const vm = consoleVm(tracker);
    return vm ? labConsoleLink(this.labId(), vm.vmid) : null;
  });

  protected readonly detailsLink = computed<LabLink | null>(() =>
    this.tracker()?.id && this.status() === 'RUNNING' ? labDetailsLink(this.labId()) : null);

  /** An extended copy, applied to the viewer's copy and the list of copies. */
  protected applyTracker(tracker: LabTracker): void {
    this.changed.emit(withTrackerChange(this.environment(), this.labId(), tracker, false, null));
  }

  protected copyStatus(copy: EnvironmentCopy): EnvironmentStatus {
    const tracker = this.copyTrackers().get(copy.target) ?? null;
    return environmentStatus(tracker, starting(this.busy()[copy.target]) ? 'STARTING' : null);
  }

  /** Deployed on a server that is offline: Start or Resume cannot reach it. */
  protected stranded(copy: EnvironmentCopy): boolean {
    return !!copy.server && copy.serverOnline === false && this.copyStatus(copy) !== 'NOT_RUNNING';
  }

  protected async startFresh(copy: EnvironmentCopy): Promise<void> {
    const name = this.environment().labName;
    const what = this.vm() ? 'VMs' : this.environment().labType === 'MIXED' ? 'VMs and containers' : 'containers';
    const choice = await firstValueFrom(this.confirm.open({
      title: `Start a fresh ${name} on ${copy.freshOn}?`,
      message: `${copy.label} is on ${copy.server}, which is offline. A fresh copy starts on ${copy.freshOn}, and progress in the old one is lost. `
        + `Its ${what} stay on ${copy.server} until someone deletes them there; the audit log lists them.`,
      confirmLabel: `Start on ${copy.freshOn}`,
    }));
    if (choice === 'confirm') await this.act(copy, 'start', true, true);
  }

  protected copyMeta(copy: EnvironmentCopy) {
    return ENVIRONMENT_STATUS_META[this.copyStatus(copy)];
  }

  protected async stop(copy: EnvironmentCopy): Promise<void> {
    const name = this.environment().labName;
    const tracker = copy.tracker ? new LabTracker(copy.tracker) : null;
    const lost = copy.target === 'shared' ? 'Everyone working in it loses their progress there.'
      : `${copy.label} loses its progress in this copy.`;
    const choice = await firstValueFrom(this.confirm.open({
      title: `Stop ${name}${copy.target === 'shared' ? '' : ` for ${copy.label}`}?`,
      message: `${tracker ? stopWarning(tracker) : ''} ${lost} To keep it, pause instead.`,
      confirmLabel: 'Stop and destroy',
      alternativeLabel: 'Pause instead',
      typeToConfirm: name,
    }));
    if (choice === 'confirm') await this.act(copy, 'stop');
    if (choice === 'alternative') await this.act(copy, 'pause');
  }

  /** Destroys the copy and starts it fresh on the same server; scores stay. */
  protected async rebuild(copy: EnvironmentCopy): Promise<void> {
    const choice = await firstValueFrom(this.confirm.open(rebuildConfirm({ target: copy.target, label: copy.label, server: copy.server,
      members: copy.members })));
    if (choice === 'confirm') await this.act(copy, 'rebuild');
  }

  /** Starts the team copies that are not running, one after another. */
  protected async startAll(): Promise<void> {
    const copies = this.teamCopiesToStart();
    this.startingAll.set(true);
    let started = 0;
    try {
      for (const copy of copies) {
        if (await this.act(copy, 'start', false)) started++;
      }
    } finally {
      this.startingAll.set(false);
    }
    const failed = copies.length - started;
    if (failed) {
      this.toast.show(`Started ${started} of ${copies.length} team copies. ${failed} did not start.`, 'bad', 6000);
    } else {
      this.toast.success(`Started ${started} team ${started === 1 ? 'copy' : 'copies'}`);
    }
  }

  /** The viewer's own copy in a per-player lab; the API picks it when no target is sent. */
  protected async actOwn(action: Action): Promise<void> {
    this.busy.update(busy => ({ ...busy, [OWN]: action }));
    try {
      const result = await firstValueFrom(this.api.environmentAction(this.labId(), action));
      if (result.environment) this.changed.emit(result.environment);
      this.toast.success(result.message);
    } catch (error) {
      this.reportFailure(error, 'Your copy');
    } finally {
      this.busy.update(({ [OWN]: _, ...rest }) => rest);
    }
  }

  protected async stopOwn(): Promise<void> {
    const tracker = this.tracker();
    const choice = await firstValueFrom(this.confirm.open({
      title: 'Stop your copy?',
      message: `${tracker ? stopWarning(tracker) : ''} You lose what you changed inside it; scores and answers stay. To keep it, pause instead.`,
      confirmLabel: 'Stop and destroy',
      alternativeLabel: 'Pause instead',
    }));
    if (choice === 'confirm') await this.actOwn('stop');
    if (choice === 'alternative') await this.actOwn('pause');
  }

  protected async rebuildOwn(): Promise<void> {
    const choice = await firstValueFrom(this.confirm.open(rebuildConfirm({ target: OWN, label: 'Your copy',
      server: this.tracker()?.remoteServer?.name ?? null })));
    if (choice === 'confirm') await this.actOwn('rebuild');
  }

  protected async leaveLine(): Promise<void> {
    await this.lineAction(OWN, undefined, 'Your place');
  }

  protected async takeOutOfLine(wait: WaitingPlayer): Promise<void> {
    await this.lineAction(`line:${wait.userId}`, `player:${wait.userId}`, wait.username);
  }

  private async lineAction(key: string, target: string | undefined, label: string): Promise<void> {
    this.busy.update(busy => ({ ...busy, [key]: 'stop' }));
    try {
      const result = await firstValueFrom(this.api.leaveLine(this.labId(), target));
      if (result.environment) this.changed.emit(result.environment);
      this.toast.success(target ? `${label}: ${result.message}` : result.message);
    } catch (error) {
      this.reportFailure(error, label);
    } finally {
      this.busy.update(({ [key]: _, ...rest }) => rest);
    }
  }

  private reportFailure(error: unknown, label: string): void {
    const body = error instanceof HttpErrorResponse ? (error.error as ApiResponse<EnvironmentActionResult> | null) : null;
    if (body?.data?.environment) this.changed.emit(body.data.environment);
    this.toast.show(`${label}: ${errorMessage(error) ?? 'That did not work. Try again.'}`, 'bad', 6000);
  }

  protected async act(copy: EnvironmentCopy, action: Action, report = true, fresh = false): Promise<boolean> {
    this.busy.update(busy => ({ ...busy, [copy.target]: action }));
    try {
      const result = await firstValueFrom(fresh
        ? this.api.environmentAction(this.labId(), action, copy.target, true)
        : this.api.environmentAction(this.labId(), action, copy.target));
      if (result.environment) this.changed.emit(result.environment);
      if (report) this.toast.success(copy.target === 'shared' ? result.message : `${copy.label}: ${result.message}`);
      return result.successful !== false;
    } catch (error) {
      const body = error instanceof HttpErrorResponse ? (error.error as ApiResponse<EnvironmentActionResult> | null) : null;
      if (body?.data?.environment) this.changed.emit(body.data.environment);
      this.toast.show(`${copy.label}: ${errorMessage(error) ?? 'That did not work. Try again.'}`, 'bad', 6000);
      return false;
    } finally {
      this.busy.update(({ [copy.target]: _, ...rest }) => rest);
    }
  }
}
