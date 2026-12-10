import { ChangeDetectionStrategy, Component, computed, model } from '@angular/core';
import { dateTime } from '../../../shared/format';
import { ClockMode, RulesDraft, rulesFrom } from './lab-rules';

let nextPauseName = 0;

/** A lab's clock, schedule, what a pause does, scoreboard freeze and answer rate. Used by the full editor and the lab's quick edit. */
@Component({
  selector: 'app-lab-rules-fields',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <div class="stack">
      <div class="field"><span class="label" id="clock-label">Lab clock</span>
        <div class="seg" role="group" aria-labelledby="clock-label">
          @for (mode of modes; track mode.value) {
            <button type="button" [class.on]="value().clock === mode.value" [attr.aria-pressed]="value().clock === mode.value"
                    (click)="patch({ clock: mode.value })">{{ mode.label }}</button>
          }
        </div>
        @if (value().clock === 'times') {
          <div class="form-grid">
            <label class="field"><span class="label">Opens</span>
              <input class="input" type="datetime-local" [value]="value().opens" (input)="patch({ opens: text($event) })"></label>
            <label class="field"><span class="label">Closes</span>
              <input class="input" type="datetime-local" [value]="value().closes" (input)="patch({ closes: text($event) })"></label>
          </div>
        } @else if (value().clock === 'duration') {
          <div class="row duration">
            <label class="field"><span class="visually-hidden">How long</span>
              <input class="input num" type="number" min="1" [value]="value().amount ?? ''" (input)="patch({ amount: count($event) })" aria-label="How long"></label>
            <select class="input" aria-label="Unit" (change)="patch({ unit: $any(text($event)) })">
              <option value="minutes" [selected]="value().unit === 'minutes'">minutes</option>
              <option value="hours" [selected]="value().unit === 'hours'">hours</option>
            </select>
            <span class="small muted">from when you save{{ closesPreview() ? ', until about ' + closesPreview() : '' }}</span>
          </div>
        }
        <span class="help">Before it opens players see the lab but not its questions; once it closes answers are refused.</span>
      </div>
      <div class="form-grid run-fields">
        <label class="check auto-run"><input type="checkbox" [checked]="value().autoRun" (change)="patch({ autoRun: checked($event) })">
          Start the lab at opens-at and stop it at closes-at</label>
        <fieldset class="field pause-stops">
          <legend class="label">When the lab is paused</legend>
          <label class="check"><input type="radio" [name]="pauseName" [checked]="!value().pauseStopsAnswers"
                 (change)="patch({ pauseStopsAnswers: false })">Pause the machines only (questions stay open)</label>
          <label class="check"><input type="radio" [name]="pauseName" [checked]="value().pauseStopsAnswers"
                 (change)="patch({ pauseStopsAnswers: true })">Pause the machines and the questions</label>
          <span class="help">For labs with an environment. A stopped lab never takes answers.</span>
        </fieldset>
      </div>
      <div class="form-grid">
        <label class="field"><span class="label">Freeze the scoreboard at</span>
          <input class="input" type="datetime-local" [value]="value().freeze" (input)="patch({ freeze: text($event) })">
          <span class="help">From then players see standings and solve counts as they were; answers still count and staff see them live. Empty for no freeze.</span>
        </label>
        <label class="field"><span class="label">Answers per minute</span>
          <input class="input num" type="number" min="0" max="600" placeholder="No limit" [value]="value().rate || ''"
                 (input)="patch({ rate: count($event) })">
          <span class="help">Per player. Extra answers are refused for the rest of the minute and are not attempts. Empty or 0 is no limit.</span>
        </label>
      </div>
    </div>
  `,
  styles: `
    :host { display: block; }
    .seg { flex-wrap: wrap; }
    .duration { align-items: center; }
    .duration .field { width: 96px; }
    .duration select { width: auto; }
    .run-fields { align-items: start; }
    .pause-stops { border: 0; margin: 0; padding: 0; min-width: 0; }
  `,
})
export class LabRulesFieldsComponent {
  readonly value = model.required<RulesDraft>();
  protected readonly pauseName = `pause-stops-${nextPauseName++}`;

  protected readonly modes: { value: ClockMode; label: string }[] = [
    { value: 'none', label: 'No time limit' },
    { value: 'times', label: 'Start and end' },
    { value: 'duration', label: 'Open for…' },
  ];
  protected readonly closesPreview = computed(() => {
    const draft = this.value();
    if (draft.clock !== 'duration' || !draft.amount) return '';
    return dateTime(rulesFrom(draft).closesAt);
  });

  protected patch(change: Partial<RulesDraft>): void {
    this.value.update(current => ({ ...current, ...change }));
  }

  protected checked(event: Event): boolean {
    return (event.target as HTMLInputElement).checked;
  }

  protected text(event: Event): string {
    return (event.target as HTMLInputElement).value;
  }

  protected count(event: Event): number | null {
    const raw = (event.target as HTMLInputElement).value.trim();
    return raw === '' ? null : Number(raw);
  }
}
