import { ChangeDetectionStrategy, Component, computed, inject, input, output } from '@angular/core';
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
import { RoomPlayStore } from '../rooms/room-play.store';
import { LabRunAction, LabRunBusy, serverBusy, serverResuming } from './manage/lab-run-busy';
import { EnvironmentActionResult, EnvironmentView, LabRunView, LabState, SecurityOnionState, SecurityOnionStatus } from '../data/play.models';

const STATE_META: Record<LabState, { label: string; tone: string; verb: string }> = {
  STOPPED: { label: 'Not started', tone: 's-off', verb: 'Stopped' },
  RUNNING: { label: 'Running', tone: 's-active', verb: 'Started' },
  PAUSED: { label: 'Paused', tone: 's-paused', verb: 'Paused' },
};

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

type Busy = LabRunAction;

const BUSY_META: Record<Busy, { label: string; note: string | null }> = {
  start: { label: 'Starting', note: null },
  pause: { label: 'Pausing', note: 'Pausing every copy. This can take a few minutes.' },
  stop: { label: 'Stopping', note: 'Stopping and removing every copy. This can take a few minutes.' },
};

/**
 * Staff controls for a lab's run: start it (a new session players join), pause it (its machines, and its questions
 * when the lab says so), resume it (each copy comes back with its players) and stop it, with the lab's own schedule.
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
          @if (busy(); as b) {
            <span class="chip state s-work" role="status"><app-icon name="spinner" size="sm" [spin]="true" />{{ busyLabel() }}…</span>
          } @else {
            <span [class]="'chip state ' + meta().tone"><span class="dot"></span>{{ meta().label }}</span>
          }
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
          </div>
        </div>

        @if (busy(); as b) {
          @if (busyMeta[b].note; as note) {<div class="small dim busy-line" role="status">{{ note }}</div>}
        }
        @if (r.session; as session) {
          <div class="small dim session-line"><app-icon name="users" size="sm" />Session {{ session.number }} · {{ session.players }}
            {{ session.players === 1 ? 'player' : 'players' }} joined</div>
        }
        <div class="small dim pause-line"><app-icon name="pause" size="sm" />{{ r.pauseStopsAnswers
          ? 'Questions close while paused' : 'Questions stay open while paused' }}</div>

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
    .session-line, .pause-line { display: flex; gap: 6px; align-items: center; }
    .state app-icon { margin-inline-end: 4px; }
  `,
})
export class LabRunComponent {
  private readonly api = inject(PlayApiService);
  private readonly confirm = inject(ConfirmService);
  private readonly toast = inject(ToastService);

  readonly labId = input.required<string>();
  readonly environment = input.required<EnvironmentView>();
  /** The lab's own name, for the Stop confirm; the lab page's or the environment's name when left out. */
  readonly roomName = input<string | null>(null);
  readonly changed = output<EnvironmentView>();

  private readonly inFlight = inject(LabRunBusy);
  private readonly lab = inject(RoomPlayStore, { optional: true });
  protected readonly sentence = sentence;
  protected readonly busyMeta = BUSY_META;
  /** A start, pause or stop in flight from any view of this lab on the page, or still running on the server. */
  protected readonly busy = computed<Busy | null>(() => this.inFlight.of(this.labId()) ?? serverBusy(this.run()));
  protected readonly busyLabel = computed(() => {
    const busy = this.busy();
    if (!busy) return '';
    const resuming = busy === 'start' && (serverResuming(this.run()) || (!serverBusy(this.run()) && this.run()?.state === 'PAUSED'));
    return resuming ? 'Resuming' : BUSY_META[busy].label;
  });
  protected readonly name = computed(() => {
    const room = this.lab?.overview()?.room;
    return this.roomName() || (room?.id === this.labId() ? room.name : null) || this.environment().labName;
  });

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
      lines.push(`Starts itself at ${dateTime(run.opensAt)}`);
    }
    if (run.closesAt && Date.parse(run.closesAt) > now) lines.push(`Stops itself at ${dateTime(run.closesAt)}`);
    return lines;
  });
  protected readonly soMeta = computed(() => SO_META[this.run()?.securityOnion?.state ?? 'unknown'] ?? SO_META.unknown);
  protected readonly soRecords = computed(() => {
    const status = this.run()?.securityOnion;
    return status ? datasetRecords(status) : '';
  });
  protected async start(): Promise<void> {
    await this.call('start', this.api.startLab(this.labId()), 'The lab did not start');
  }

  protected async pause(): Promise<void> {
    await this.call('pause', this.api.pauseLab(this.labId()), 'The lab could not be paused');
  }

  protected async stop(): Promise<void> {
    const name = this.name();
    const running = this.run()?.state === 'RUNNING';
    const choice = await firstValueFrom(this.confirm.open({
      title: `Stop ${name}?`,
      message: 'Every copy is stopped and destroyed, the waiting line is emptied and the session ends, so players join again next time. '
        + `They lose what they changed inside their copies; scores and answers stay.${running ? ' To keep the copies, pause the lab instead.' : ''}`,
      confirmLabel: 'Stop lab',
      ...(running ? { alternativeLabel: 'Pause instead' } : {}),
      typeToConfirm: name,
    }));
    if (choice === 'confirm') await this.call('stop', this.api.stopLab(this.labId()), 'The lab could not be stopped');
    if (choice === 'alternative') await this.pause();
  }

  private async call(kind: Busy, request: Observable<EnvironmentActionResult>, failed: string): Promise<boolean> {
    if (this.busy()) return false;
    const labId = this.labId();
    this.inFlight.begin(labId, kind);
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
      this.inFlight.end(labId, kind);
    }
  }
}
