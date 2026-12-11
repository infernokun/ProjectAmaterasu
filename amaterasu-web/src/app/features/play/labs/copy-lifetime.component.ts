import { ChangeDetectionStrategy, Component, DestroyRef, NgZone, computed, inject, input, output, signal } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { ToastService } from '../../../shared/services/toast.service';
import { IconComponent } from '../../../shared/ui/icon.component';
import { PlayApiService } from '../data/play-api.service';
import { RoomPlayStore } from '../rooms/room-play.store';
import { EXTEND_WITHIN_MS, canExtend, copyLifetime, lifetimeDetail, lifetimeLabel, minutes, nextPause } from './copy-lifetime';

/** How long a running copy has before it pauses on its own, with Extend when that is close. */
@Component({
  selector: 'app-copy-lifetime',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent],
  template: `
    @if (life(); as life) {
      <span class="chip lifetime" [class.s-warn]="soon()" [class.s-off]="!soon()" [attr.title]="detail()">
        <app-icon name="clock" size="sm" />{{ label() }}</span>
      @if (showExtend()) {
        <button type="button" class="btn sm extend" [disabled]="extending()" (click)="extend()"
                [attr.title]="'Adds ' + step() + '. ' + left()">
          @if (extending()) {<app-icon name="spinner" size="sm" [spin]="true" />}Extend {{ step() }}</button>
      }
    }
  `,
  styles: `:host { display: inline-flex; gap: 6px; align-items: center; flex-wrap: wrap; }`,
})
export class CopyLifetimeComponent {
  private readonly api = inject(PlayApiService);
  private readonly toast = inject(ToastService);

  readonly tracker = input<LabTracker | null>(null);
  /** The viewer may extend this copy: its players, or those who run the lab. */
  readonly allowExtend = input(false);
  /** The copy after Extend, as a raw tracker. */
  readonly extended = output<LabTracker>();

  private readonly tick = signal(Date.now());
  // Inside a lab, by the server's clock
  private readonly lab = inject(RoomPlayStore, { optional: true });
  protected readonly now = computed(() => this.tick() + (this.lab?.clockOffset() ?? 0));
  protected readonly extending = signal(false);

  protected readonly life = computed(() => copyLifetime(this.tracker()));
  protected readonly label = computed(() => (this.life() ? lifetimeLabel(this.life()!, this.now()) : ''));
  protected readonly detail = computed(() => (this.life() ? lifetimeDetail(this.life()!, this.now()) : null));
  protected readonly soon = computed(() => {
    const life = this.life();
    const next = life ? nextPause(life) : null;
    return !!next && next.at - this.now() <= EXTEND_WITHIN_MS;
  });
  protected readonly showExtend = computed(() => {
    const life = this.life();
    return !!life && this.allowExtend() && canExtend(life) && life.expiresAt! - this.now() <= EXTEND_WITHIN_MS;
  });
  protected readonly step = computed(() => minutes(this.life()?.extendMinutes ?? 0));
  protected readonly left = computed(() => {
    const count = this.life()?.extensionsLeft ?? 0;
    return count === 1 ? 'This is the last extend.' : `${count} extends left.`;
  });

  constructor() {
    // Outside the zone, so the ticking never keeps a page from settling
    const timer = inject(NgZone).runOutsideAngular(() => setInterval(() => this.tick.set(Date.now()), 15_000));
    inject(DestroyRef).onDestroy(() => clearInterval(timer));
  }

  protected async extend(): Promise<void> {
    const tracker = this.tracker();
    if (!tracker?.id) return;
    this.extending.set(true);
    try {
      const raw = await firstValueFrom(this.api.extendCopy(tracker.id));
      const updated = new LabTracker(raw);
      this.extended.emit(updated);
      this.tick.set(Date.now());
      this.toast.success(`Extended by ${this.step()}`);
    } catch (error) {
      this.toast.error('The copy could not be extended. Try again.', error);
    } finally {
      this.extending.set(false);
    }
  }
}
