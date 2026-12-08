import { ChangeDetectionStrategy, Component, computed, inject } from '@angular/core';
import { LabStart, PreferencesStore } from '../../core/theme/preferences.store';

/** How labs open and behave for you, and motion. Saved to this browser. */
@Component({
  selector: 'app-preferences-setting',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <div class="field">
      <span class="label" id="start-label">Open a lab on</span>
      <div class="seg" role="radiogroup" aria-labelledby="start-label">
        @for (option of starts; track option.value) {
          <button type="button" role="radio" [class.on]="store.labStart() === option.value"
                  [attr.aria-checked]="store.labStart() === option.value" (click)="store.set({ labStart: option.value })">{{ option.label }}</button>
        }
      </div>
      <span class="help">{{ startHelp() }}</span>
    </div>
    <label class="check-row">
      <input type="checkbox" [checked]="store.hideSolved()" (change)="store.set({ hideSolved: $any($event.target).checked })">
      <span><strong>Hide solved questions</strong><span class="help">The board starts on Unsolved; switch to All any time.</span></span>
    </label>
    <label class="check-row">
      <input type="checkbox" [checked]="store.reduceMotion()" (change)="store.set({ reduceMotion: $any($event.target).checked })">
      <span><strong>Reduce motion</strong><span class="help">No transitions or animations, even where your system allows them.</span></span>
    </label>
    @if (folded()) {
      <div class="row between">
        <span class="help">{{ folded() }} folded {{ folded() === 1 ? 'section' : 'sections' }} on the Labs and Servers pages.</span>
        <button type="button" class="btn sm" (click)="unfoldAll()">Unfold all</button>
      </div>
    }
  `,
  styles: `
    :host { display: flex; flex-direction: column; gap: var(--gap-stack-loose); }
    .seg { align-self: flex-start; }
    .check-row { display: flex; align-items: flex-start; gap: 10px; cursor: pointer; }
    .check-row input { width: 16px; height: 16px; margin-top: 2px; accent-color: var(--accent); }
    .check-row > span { display: flex; flex-direction: column; gap: 2px; }
  `,
})
export class PreferencesSettingComponent {
  protected readonly store = inject(PreferencesStore);
  protected readonly starts: { value: LabStart; label: string }[] = [
    { value: 'auto', label: 'Scenario, then board' },
    { value: 'challenges', label: 'Challenges' },
    { value: 'scenario', label: 'Scenario' },
  ];
  protected readonly startHelp = computed(() => ({
    auto: 'The scenario until you have scored in that lab, then the challenge board.',
    challenges: 'Always the challenge board.',
    scenario: 'Always the scenario first.',
  })[this.store.labStart()]);
  protected readonly folded = computed(() => Object.keys(this.store.collapsed()).length);

  protected unfoldAll(): void {
    for (const key of Object.keys(this.store.collapsed())) this.store.toggleCollapsed(key);
  }
}
