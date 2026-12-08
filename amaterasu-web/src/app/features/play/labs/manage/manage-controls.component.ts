import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { clock, dateTime } from '../../../../shared/format';
import { ToastService } from '../../../../shared/services/toast.service';
import { IconComponent } from '../../../../shared/ui/icon.component';
import { RoomPlayStore } from '../../rooms/room-play.store';
import { LabClockComponent } from '../lab-clock.component';
import { LabManageApi } from './lab-manage-api.service';
import { LabControls } from './lab-manage.models';
import { ManageActions } from './manage-actions.service';

/** Pausing submissions and freezing the scoreboard players see, with the lab's clock. In Manage and the live view. */
@Component({
  selector: 'app-manage-controls',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent, LabClockComponent],
  template: `
    @if (controls(); as c) {
      <div class="card controls" role="group" aria-label="Lab controls">
        <div class="ctl">
          <span class="kpi-label">Submissions</span>
          <span [class]="'chip ' + (c.submissionsPaused ? 's-paused' : 's-active')"><span class="dot"></span>{{ c.submissionsPaused ? 'Paused' : 'Open' }}</span>
          <button type="button" class="btn sm" [disabled]="busy()" (click)="setPaused(!c.submissionsPaused)">
            <app-icon [name]="c.submissionsPaused ? 'play' : 'pause'" size="sm" />{{ c.submissionsPaused ? 'Resume' : 'Pause' }}</button>
        </div>
        <div class="ctl">
          <span class="kpi-label">Scoreboard</span>
          <span class="small" [title]="c.rules.freezeAt ? 'Players see standings as of ' + fmt.dateTime(c.rules.freezeAt) : 'Players see standings live'">{{ freezeLabel() }}</span>
          @if (c.rules.freezeAt) {
            <button type="button" class="btn sm ghost" [disabled]="busy()" (click)="setFreeze(null)">Unfreeze</button>
          } @else {
            <button type="button" class="btn sm" [disabled]="busy()" (click)="setFreeze(now())">Freeze now</button>
          }
        </div>
        @if (c.rules.opensAt || c.rules.closesAt) {
          <div class="ctl"><span class="kpi-label">Clock</span><app-lab-clock [room]="c.rules" /></div>
        }
        @if (c.rules.answersPerMinute) {
          <div class="ctl"><span class="kpi-label">Rate</span><span class="small">{{ c.rules.answersPerMinute }} answers a minute</span></div>
        }
      </div>
    }
  `,
  styles: `
    :host { display: block; }
    .controls { display: flex; flex-wrap: wrap; gap: 10px 22px; align-items: center; padding: 10px var(--pad-card); }
    .ctl { display: flex; align-items: center; gap: 8px; min-height: 32px; }
    .ctl .kpi-label { margin: 0; }
  `,
})
export class ManageControlsComponent {
  private readonly api = inject(LabManageApi);
  private readonly actions = inject(ManageActions, { optional: true });
  private readonly toast = inject(ToastService);
  private readonly lab = inject(RoomPlayStore, { optional: true });

  /** The lab; inside Manage it comes from the page. */
  readonly labId = input<string | null>(null);
  private readonly id = computed(() => this.labId() ?? this.actions?.labId() ?? '');
  protected readonly controls = signal<LabControls | null>(null);
  protected readonly busy = signal(false);
  protected readonly fmt = { dateTime };
  protected readonly freezeLabel = computed(() => {
    const freezeAt = this.controls()?.rules.freezeAt;
    if (!freezeAt) return 'Live';
    return Date.parse(freezeAt) <= Date.now() ? `Frozen at ${clock(freezeAt)}` : `Freezes ${dateTime(freezeAt)}`;
  });

  constructor() {
    effect(() => {
      const id = this.id();
      this.actions?.version();
      if (id) untracked(() => this.load(id));
    });
  }

  protected now(): string {
    return new Date().toISOString();
  }

  private async load(id: string): Promise<void> {
    try {
      const controls = await firstValueFrom(this.api.controls(id));
      if (id === this.id()) this.controls.set(controls);
    } catch {
      // The page says when the viewer cannot manage the lab
    }
  }

  protected async setPaused(paused: boolean): Promise<void> {
    await this.change(() => this.api.pause(this.id(), paused), paused ? 'Submissions could not be paused.' : 'Submissions could not be resumed.');
  }

  protected async setFreeze(freezeAt: string | null): Promise<void> {
    await this.change(() => this.api.freeze(this.id(), freezeAt),
      freezeAt ? 'The scoreboard could not be frozen.' : 'The scoreboard could not be unfrozen.');
  }

  private async change(call: () => ReturnType<LabManageApi['pause']>, failed: string): Promise<void> {
    this.busy.set(true);
    try {
      const { data, message } = await firstValueFrom(call());
      this.controls.set(data);
      this.toast.success(message);
      this.actions?.changed();
      await this.lab?.reload();
    } catch (error) {
      this.toast.error(failed, error);
    } finally {
      this.busy.set(false);
    }
  }
}
