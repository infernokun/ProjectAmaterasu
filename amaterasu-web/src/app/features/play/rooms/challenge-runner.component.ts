import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { SessionStore } from '../../../core/stores/session.store';
import { ToastService } from '../../../shared/services/toast.service';
import { CodeEditorComponent } from '../../../shared/ui/code-editor.component';
import { IconComponent } from '../../../shared/ui/icon.component';
import { ChallengeView, RunResult } from '../data/play.models';
import { PlayApiService } from '../data/play-api.service';
import { RoomPlayStore } from './room-play.store';

/**
 * A CODE question's editor and Run & submit, or a CHECK question's Check my work. The lab's checker runs in the
 * player's own copy; what it said and what the program printed show below.
 */
@Component({
  selector: 'app-challenge-runner',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [CodeEditorComponent, IconComponent],
  template: `
    <div class="stack">
      @if (isCode()) {
        <div class="row between">
          <label class="label" for="code-in">Your code<span class="muted small"> · {{ languageLabel() }}</span></label>
          <span class="small muted">{{ attemptsLabel() }}</span>
        </div>
        <app-code-editor inputId="code-in" label="Your code" describedBy="code-help" [value]="code()" (valueChange)="edit($event)"
                         [readonly]="!canAnswer() || store.submitting()" />
        @if (canAnswer()) {
          <div class="row">
            <button type="button" class="btn primary" (click)="runCode()" [disabled]="store.submitting() || !code().trim()">
              @if (store.submitting()) {<app-icon name="spinner" size="sm" [spin]="true" />}Run &amp; submit</button>
            <button type="button" class="btn ghost" (click)="reset()" [disabled]="store.submitting() || code() === starter()">Reset to starter</button>
          </div>
          <span class="help" id="code-help">Runs in your environment and is judged by what it does. A failing run counts as an attempt; a run the checker cannot judge does not. Tab indents; press Esc then Tab to leave the editor.</span>
        } @else {
          <span class="help" id="code-help">The code you last ran.</span>
        }
      } @else if (canAnswer()) {
        <div class="row between">
          <button type="button" class="btn primary" (click)="check()" [disabled]="store.submitting()">
            @if (store.submitting()) {<app-icon name="spinner" size="sm" [spin]="true" />}Check my work</button>
          <span class="small muted">{{ attemptsLabel() }}</span>
        </div>
        <span class="help">The checker looks at your environment as it is now. A failing check counts as an attempt.</span>
      }
      <div aria-live="polite" class="stack">
        @if (result(); as r) {
          <div class="banner" [class.ok]="r.passed" [class.bad]="!r.passed">
            <app-icon [name]="r.passed ? 'check' : 'close'" />
            <div><strong>{{ r.passed ? 'Passed.' : 'Not yet.' }}</strong> {{ r.message }}</div>
          </div>
          @if (r.output) {
            <div class="stack tight">
              <span class="label">Output</span>
              <pre class="output" tabindex="0" aria-label="Program output">{{ r.output }}</pre>
            </div>
          }
        }
        @if (store.answerError()) {
          <div class="banner bad" role="alert"><app-icon name="alert" /><div>{{ store.answerError() }}</div></div>
        }
      </div>
    </div>
  `,
  styles: `
    :host { display: block; }
    .output { margin: 0; max-height: 260px; overflow: auto; padding: 10px 12px; border: 1px solid var(--border);
      border-radius: var(--radius); background: var(--surface-2); font-family: var(--font-mono); font-size: 12.5px;
      line-height: 1.5; white-space: pre-wrap; overflow-wrap: anywhere; }
  `,
})
export class ChallengeRunnerComponent {
  protected readonly store = inject(RoomPlayStore);
  private readonly api = inject(PlayApiService);
  private readonly toast = inject(ToastService);
  private readonly session = inject(SessionStore);

  readonly challenge = input.required<ChallengeView>();
  readonly canAnswer = input(false);

  protected readonly code = signal('');
  protected readonly result = signal<RunResult | null>(null);
  private edited = false;

  protected readonly isCode = computed(() => this.challenge().kind === 'CODE');
  protected readonly starter = computed(() => this.challenge().starterCode ?? '');
  protected readonly languageLabel = computed(() => {
    const language = this.challenge().language ?? 'python';
    return language.charAt(0).toUpperCase() + language.slice(1);
  });
  protected readonly attemptsLabel = computed(() => {
    const { attempts, maxAttempts } = this.challenge();
    return maxAttempts ? `${attempts} of ${maxAttempts} attempts used` : `${attempts} ${attempts === 1 ? 'attempt' : 'attempts'} so far`;
  });

  // Reloads hand in a new object for the same question; only a new id resets the editor and verdict
  private readonly challengeId = computed(() => this.challenge().id);

  constructor() {
    effect(() => {
      const id = this.challengeId();
      untracked(() => {
        this.edited = false;
        this.result.set(null);
        this.code.set(this.starter());
        if (this.isCode()) void this.loadLast(id);
      });
    });
  }

  private async loadLast(id: string): Promise<void> {
    const roomId = this.store.roomId();
    if (!roomId) return;
    try {
      const last = await firstValueFrom(this.api.lastCode(roomId, id));
      if (last !== null && !this.edited && this.challenge().id === id) this.code.set(last);
    } catch {
      // The starter code stays
    }
  }

  protected edit(code: string): void {
    this.edited = true;
    this.code.set(code);
    this.store.clearAnswerError();
  }

  protected reset(): void {
    this.edited = true;
    this.code.set(this.starter());
  }

  protected runCode(): Promise<void> {
    return this.run(this.code());
  }

  protected check(): Promise<void> {
    return this.run(null);
  }

  private async run(code: string | null): Promise<void> {
    const challenge = this.challenge();
    this.result.set(null);
    const result = await this.store.run(challenge, code);
    if (!result) return;
    this.result.set(result);
    if (result.passed) {
      this.toast.success(`Passed. +${challenge.points} pts to ${this.session.username()}`);
    }
  }
}
