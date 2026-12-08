import { ChangeDetectionStrategy, Component, DestroyRef, NgZone, computed, effect, inject, input, output, signal, untracked } from '@angular/core';
import { dateTime } from '../../../shared/format';
import { IconComponent } from '../../../shared/ui/icon.component';
import { LabPhase, RoomOverview } from '../data/play.models';
import { clockOffset, labClock } from './lab-clock';

/** The lab's countdown: "2 h 14 m left", "Opens in 35 m" or "Closed". Nothing for a lab without a clock. */
@Component({
  selector: 'app-lab-clock',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent],
  template: `
    @if (state().label) {
      <span [class]="'chip s-' + state().tone" role="timer" [title]="title()"><app-icon name="clock" size="sm" />{{ state().label }}</span>
    }
  `,
})
export class LabClockComponent {
  readonly room = input.required<Pick<RoomOverview['room'], 'opensAt' | 'closesAt' | 'serverTime'>>();
  /** The clock moved on: the lab opened or closed. */
  readonly phaseChange = output<LabPhase>();

  private readonly now = signal(Date.now());
  private readonly offset = computed(() => clockOffset(this.room().serverTime));
  protected readonly state = computed(() => labClock(this.room(), this.now() + this.offset()));
  protected readonly title = computed(() => [
    this.room().opensAt ? `Opens ${dateTime(this.room().opensAt)}` : null,
    this.room().closesAt ? `Closes ${dateTime(this.room().closesAt)}` : null,
  ].filter(Boolean).join(' · '));

  constructor() {
    const zone = inject(NgZone);
    let timer: ReturnType<typeof setInterval> | null = null;
    const stop = () => {
      if (timer) clearInterval(timer);
      timer = null;
    };
    // Ticks only while there is a clock to show
    effect(() => {
      const timed = !!this.room().opensAt || !!this.room().closesAt;
      untracked(() => {
        if (timed && !timer) {
          // Outside the zone, so a ticking clock never keeps tests from settling
          timer = zone.runOutsideAngular(() => setInterval(() => this.now.set(Date.now()), 1000));
        } else if (!timed) {
          stop();
        }
      });
    });
    inject(DestroyRef).onDestroy(stop);
    let last: LabPhase | null = null;
    effect(() => {
      const phase = this.state().phase;
      if (last !== null && phase !== last) untracked(() => this.phaseChange.emit(phase));
      last = phase;
    });
  }
}
