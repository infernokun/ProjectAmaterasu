import { ChangeDetectionStrategy, Component, WritableSignal, computed, inject, input, output, signal } from '@angular/core';
import { HttpErrorResponse } from '@angular/common/http';
import { Observable, firstValueFrom } from 'rxjs';
import { errorMessage } from '../../../core/http-error';
import { ApiResponse } from '../../../models/api-response.model';
import { dateTime } from '../../../shared/format';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { IconComponent } from '../../../shared/ui/icon.component';
import { sentence } from '../../admin/servers/server-health';
import { PlayApiService } from '../data/play-api.service';
import { EnvironmentActionResult, EnvironmentView, LabRunView, LabState, PrepareProgress, Roster, SecurityOnionState, SecurityOnionStatus }
  from '../data/play.models';

const STATE_META: Record<LabState, { label: string; tone: string; verb: string }> = {
  STOPPED: { label: 'Not started', tone: 's-off', verb: 'Stopped' },
  RUNNING: { label: 'Running', tone: 's-active', verb: 'Started' },
  PAUSED: { label: 'Paused', tone: 's-paused', verb: 'Paused' },
};

const EMPTY_ROSTER: Roster = { everyone: false, teamIds: [], playerIds: [] };

const SO_META: Record<SecurityOnionState, { label: string; tone: string; busy?: boolean }> = {
  loaded: { label: 'Loaded', tone: 's-active' },
  loading: { label: 'Loading', tone: 's-work', busy: true },
  unloading: { label: 'Removing', tone: 's-work', busy: true },
  not_loaded: { label: 'Not loaded', tone: 's-warn' },
  partial: { label: 'Partly loaded', tone: 's-warn' },
  unknown: { label: 'Unknown', tone: 's-warn' },
  missing: { label: 'Not uploaded', tone: 's-bad' },
  failed: { label: 'Failed', tone: 's-bad' },
  unreachable: { label: 'Unreachable', tone: 's-bad' },
  no_server: { label: 'No server', tone: 's-bad' },
};

/** "16,503 records", or "8,734 of 16,503 records" while a load counts up; empty without a count. */
export function datasetRecords(status: SecurityOnionStatus): string {
  if (status.records == null) return '';
  const n = (value: number) => value.toLocaleString('en-US');
  return status.state === 'loading' && status.expectedRecords != null && status.expectedRecords !== status.records
    ? `${n(status.records)} of ${n(status.expectedRecords)} records` : `${n(status.records)} ${status.records === 1 ? 'record' : 'records'}`;
}

/** "Preparing 12 copies: 5 ready, 2 starting, 3 in line, 1 failed". */
export function prepareLine(progress: PrepareProgress): string {
  const parts = [`${progress.ready} ready`];
  if (progress.starting) parts.push(`${progress.starting} starting`);
  if (progress.waiting) parts.push(`${progress.waiting} in line`);
  if (progress.failed) parts.push(`${progress.failed} failed`);
  const copies = `${progress.total} ${progress.total === 1 ? 'copy' : 'copies'}`;
  const lead = progress.cancelled ? `Stopped preparing ${copies}` : progress.done ? `Prepared ${copies}` : `Preparing ${copies}`;
  return `${lead}: ${parts.join(', ')}`;
}

type Busy = 'start' | 'pause' | 'stop' | 'prepare' | 'roster';

/**
 * Staff controls for a lab's run: start, pause and stop it for players, prepare copies for everyone or
 * chosen teams and players, keep that choice as the lab's roster, and the lab's own schedule.
 */
@Component({
  selector: 'app-lab-run',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent],
  template: `
    @if (run(); as r) {
      <div class="lab-run stack tight" role="group" aria-label="Lab run">
        <div class="row run-head">
          <span class="kpi-label">Lab</span>
          <span [class]="'chip state ' + meta().tone"><span class="dot"></span>{{ meta().label }}</span>
          @if (changedLine(); as line) {<span class="small muted when">{{ line }}</span>}
          <span class="grow"></span>
          <div class="row run-actions">
            @if (r.state !== 'RUNNING') {
              <button type="button" class="btn sm primary" [disabled]="!!busy()" (click)="start()">
                @if (busy() === 'start') {<app-icon name="spinner" size="sm" [spin]="true" />} @else {<app-icon name="play" size="sm" />}
                {{ r.state === 'PAUSED' ? 'Resume lab' : 'Start lab' }}</button>
            } @else {
              <button type="button" class="btn sm" [disabled]="!!busy()" (click)="pause()">
                @if (busy() === 'pause') {<app-icon name="spinner" size="sm" [spin]="true" />} @else {<app-icon name="pause" size="sm" />}
                Pause lab</button>
            }
            @if (r.state !== 'STOPPED') {
              <button type="button" class="btn sm danger" [disabled]="!!busy()" (click)="stop()">
                @if (busy() === 'stop') {<app-icon name="spinner" size="sm" [spin]="true" />} @else {<app-icon name="stop" size="sm" />}
                Stop lab</button>
            }
            <button type="button" class="btn sm ghost picker-toggle" [attr.aria-expanded]="picking()" (click)="togglePicker()">
              <app-icon name="users" size="sm" />Prepare copies for…</button>
          </div>
        </div>

        @for (line of schedule(); track line) {
          <div class="small dim schedule"><app-icon name="clock" size="sm" />{{ line }}</div>
        }

        @if (r.securityOnion; as so) {
          <div class="so stack tight" [attr.title]="so.server ? 'On ' + so.server : null">
            <div class="row so-head small">
              <app-icon name="shield" size="sm" />
              <span>Security Onion · <span class="mono">{{ so.dataset }}</span></span>
              <span [class]="'chip so-state ' + soMeta().tone">
                @if (soMeta().busy) {<app-icon name="spinner" size="sm" [spin]="true" />} @else {<span class="dot"></span>}{{ soMeta().label }}</span>
              @if (soRecords(); as records) {<span class="dim so-records">{{ records }}</span>}
            </div>
            @if (so.message) {<div class="small muted so-message">{{ sentence(so.message) }}</div>}
          </div>
        }

        @if (rosterLine(); as line) {
          <div class="row roster small">
            <span><span class="muted">Saved roster:</span> {{ line }}</span>
            <button type="button" class="btn sm ghost" [disabled]="!!busy()" (click)="clearRoster()">Clear</button>
          </div>
        }

        @if (picking()) {
          <div class="picker stack tight" aria-label="Prepare copies for">
            <div class="row choose" role="radiogroup" aria-label="Whose copies">
              <label class="check"><input type="radio" name="prep-who" [checked]="everyone()" (change)="everyone.set(true)">Everyone who can see the lab</label>
              <label class="check"><input type="radio" name="prep-who" [checked]="!everyone()" (change)="everyone.set(false)">Chosen teams and players</label>
            </div>
            @if (!everyone()) {
              <div class="lists">
                <fieldset class="pick-list">
                  <legend class="label">Teams</legend>
                  @for (team of r.choices.teams; track team.id) {
                    <label class="check"><input type="checkbox" [attr.data-team]="team.id" [checked]="teamIds().includes(team.id)"
                           (change)="toggle(teamIds, team.id)">{{ team.name }}<span class="small muted">{{ team.members }} {{ team.members === 1 ? 'member' : 'members' }}</span></label>
                  } @empty {
                    <span class="small muted">No teams</span>
                  }
                </fieldset>
                <fieldset class="pick-list">
                  <legend class="label">Players</legend>
                  @for (player of r.choices.players; track player.id) {
                    <label class="check"><input type="checkbox" [attr.data-player]="player.id" [checked]="playerIds().includes(player.id)"
                           (change)="toggle(playerIds, player.id)">{{ player.username }}@if (teamName(player.teamId); as team) {<span class="small muted">{{ team }}</span>}</label>
                  } @empty {
                    <span class="small muted">No players</span>
                  }
                </fieldset>
              </div>
              <span class="help">A player on a team gets their team's copy.</span>
            }
            <label class="check"><input type="checkbox" class="save-roster" [checked]="save()" (change)="save.set($any($event.target).checked)">
              Save as this lab's roster (prepared before it opens)</label>
            <div class="row">
              <button type="button" class="btn sm primary prepare" [disabled]="!!busy() || !picked()" (click)="prepare()">
                @if (busy() === 'prepare') {<app-icon name="spinner" size="sm" [spin]="true" />}Prepare</button>
              @if (r.state !== 'RUNNING') {
                <button type="button" class="btn sm start-with" [disabled]="!!busy() || !picked()" (click)="start(true)">
                  <app-icon name="play" size="sm" />{{ r.state === 'PAUSED' ? 'Resume lab' : 'Start lab' }} and prepare</button>
              }
              <button type="button" class="btn sm ghost" (click)="picking.set(false)">Cancel</button>
            </div>
          </div>
        }

        @if (r.prepare; as p) {
          <div class="progress stack tight" role="status" aria-live="polite">
            <div class="row between small">
              <span class="prep-line">{{ progressLine() }}</span>
              <span class="muted">{{ p.by ? 'by ' + p.by + ' · ' : '' }}{{ fmt.dateTime(p.startedAt) }}</span>
            </div>
            <div class="bar" [class.ok]="p.done && !p.failed" [class.warn]="!!p.failed" aria-hidden="true"><span [style.width.%]="progressPct()"></span></div>
            @if (p.failures.length) {
              <ul class="failures small s-bad">
                @for (failure of p.failures; track $index) {<li>{{ failure }}</li>}
              </ul>
            }
          </div>
        }
      </div>
    }
  `,
  styles: `
    :host { display: block; }
    .run-head { gap: 8px; align-items: center; flex-wrap: wrap; }
    .run-head .kpi-label { margin: 0; }
    .run-actions { gap: 8px; flex-wrap: wrap; }
    .schedule { display: flex; gap: 6px; align-items: center; }
    .so-head { gap: 6px 8px; align-items: center; flex-wrap: wrap; }
    .so-message { padding-left: 22px; }
    .roster { gap: 8px; align-items: center; }
    .picker { border: 1px solid var(--border); border-radius: 10px; background: var(--surface-2); padding: 10px 12px; }
    .choose { gap: 4px 18px; flex-wrap: wrap; }
    .lists { display: grid; grid-template-columns: repeat(auto-fit, minmax(180px, 1fr)); gap: 10px; }
    .pick-list { border: 0; margin: 0; padding: 0; max-height: 220px; overflow-y: auto; min-width: 0; }
    .pick-list .check { min-height: 28px; gap: 8px; }
    .pick-list .small { margin-left: auto; }
    .failures { margin: 0; padding-left: 1.2em; }
  `,
})
export class LabRunComponent {
  private readonly api = inject(PlayApiService);
  private readonly confirm = inject(ConfirmService);
  private readonly toast = inject(ToastService);

  readonly labId = input.required<string>();
  readonly environment = input.required<EnvironmentView>();
  readonly changed = output<EnvironmentView>();

  protected readonly fmt = { dateTime };
  protected readonly sentence = sentence;
  protected readonly busy = signal<Busy | null>(null);
  protected readonly picking = signal(false);
  protected readonly everyone = signal(true);
  protected readonly teamIds = signal<string[]>([]);
  protected readonly playerIds = signal<string[]>([]);
  protected readonly save = signal(false);

  protected readonly run = computed<LabRunView | null>(() => this.environment().labRun ?? null);
  protected readonly meta = computed(() => STATE_META[this.run()?.state ?? 'STOPPED']);
  protected readonly changedLine = computed(() => {
    const run = this.run();
    if (!run?.changedAt) return null;
    return `${this.meta().verb} ${dateTime(run.changedAt)}${run.changedBy ? ` by ${run.changedBy}` : ''}`;
  });
  protected readonly schedule = computed(() => {
    const run = this.run();
    if (!run?.autoRun) return [];
    const now = Date.now();
    const lines: string[] = [];
    if (run.opensAt && Date.parse(run.opensAt) > now) {
      lines.push(`Starts itself at ${dateTime(run.opensAt)}${run.roster ? ` and prepares the roster ${run.prepareLeadMinutes} min before` : ''}`);
    }
    if (run.closesAt && Date.parse(run.closesAt) > now) lines.push(`Stops itself at ${dateTime(run.closesAt)}`);
    return lines;
  });
  protected readonly rosterLine = computed(() => {
    const run = this.run();
    const roster = run?.roster;
    if (!run || !roster) return null;
    if (roster.everyone) return 'everyone who can see the lab';
    const teams = roster.teamIds.map(id => run.choices.teams.find(team => team.id === id)?.name ?? 'a team');
    const players = roster.playerIds.map(id => run.choices.players.find(player => player.id === id)?.username ?? 'a player');
    const names = [...teams, ...players];
    return names.length ? names.join(', ') : null;
  });
  protected readonly soMeta = computed(() => SO_META[this.run()?.securityOnion?.state ?? 'unknown'] ?? SO_META.unknown);
  protected readonly soRecords = computed(() => {
    const status = this.run()?.securityOnion;
    return status ? datasetRecords(status) : '';
  });
  protected readonly picked = computed(() => this.everyone() || this.teamIds().length > 0 || this.playerIds().length > 0);
  protected readonly progressLine = computed(() => {
    const progress = this.run()?.prepare;
    return progress ? prepareLine(progress) : '';
  });
  protected readonly progressPct = computed(() => {
    const progress = this.run()?.prepare;
    if (!progress?.total) return progress?.done ? 100 : 0;
    return Math.round(((progress.ready + progress.failed) / progress.total) * 100);
  });

  protected teamName(teamId: string | null): string | null {
    return teamId ? this.run()?.choices.teams.find(team => team.id === teamId)?.name ?? null : null;
  }

  /** Opens the picker on the saved roster, or everyone. */
  protected togglePicker(): void {
    if (this.picking()) {
      this.picking.set(false);
      return;
    }
    const roster = this.run()?.roster;
    this.everyone.set(!roster || roster.everyone);
    this.teamIds.set(roster?.teamIds ?? []);
    this.playerIds.set(roster?.playerIds ?? []);
    this.save.set(false);
    this.picking.set(true);
  }

  protected toggle(list: WritableSignal<string[]>, id: string): void {
    list.update(ids => (ids.includes(id) ? ids.filter(other => other !== id) : [...ids, id]));
  }

  private roster(): Roster {
    return this.everyone() ? { everyone: true, teamIds: [], playerIds: [] }
      : { everyone: false, teamIds: this.teamIds(), playerIds: this.playerIds() };
  }

  protected async start(withRoster = false): Promise<void> {
    const roster = withRoster ? { ...this.roster(), save: this.save() } : undefined;
    if (await this.call('start', this.api.startLab(this.labId(), roster), 'The lab did not start') && withRoster) this.picking.set(false);
  }

  protected async pause(): Promise<void> {
    await this.call('pause', this.api.pauseLab(this.labId()), 'The lab could not be paused');
  }

  protected async stop(): Promise<void> {
    const name = this.environment().labName;
    const running = this.run()?.state === 'RUNNING';
    const choice = await firstValueFrom(this.confirm.open({
      title: `Stop ${name}?`,
      message: 'Every copy is stopped and destroyed and the waiting line is emptied. Players lose what they changed inside their copies; '
        + `scores and answers stay.${running ? ' To keep the copies, pause the lab instead.' : ''}`,
      confirmLabel: 'Stop lab',
      ...(running ? { alternativeLabel: 'Pause instead' } : {}),
      typeToConfirm: name,
    }));
    if (choice === 'confirm') await this.call('stop', this.api.stopLab(this.labId()), 'The lab could not be stopped');
    if (choice === 'alternative') await this.pause();
  }

  protected async prepare(): Promise<void> {
    if (await this.call('prepare', this.api.prepareCopies(this.labId(), { ...this.roster(), save: this.save() }), 'Copies could not be prepared')) {
      this.picking.set(false);
    }
  }

  protected async clearRoster(): Promise<void> {
    await this.call('roster', this.api.saveRoster(this.labId(), EMPTY_ROSTER), 'The roster could not be cleared');
  }

  private async call(kind: Busy, request: Observable<EnvironmentActionResult>, failed: string): Promise<boolean> {
    this.busy.set(kind);
    try {
      const result = await firstValueFrom(request);
      if (result.environment) this.changed.emit(result.environment);
      if (result.successful === false) {
        this.toast.show(result.message || failed, 'bad', 6000);
        return false;
      }
      this.toast.success(result.message);
      return true;
    } catch (error) {
      const body = error instanceof HttpErrorResponse ? (error.error as ApiResponse<EnvironmentActionResult> | null) : null;
      if (body?.data?.environment) this.changed.emit(body.data.environment);
      this.toast.show(`${failed}: ${errorMessage(error) ?? 'try again.'}`, 'bad', 6000);
      return false;
    } finally {
      this.busy.set(null);
    }
  }
}
