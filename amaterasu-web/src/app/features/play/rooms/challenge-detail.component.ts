import { TitleCasePipe } from '@angular/common';
import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { SessionStore } from '../../../core/stores/session.store';
import { ago, clock, dateTime } from '../../../shared/format';
import { ToastService } from '../../../shared/services/toast.service';
import { IconComponent } from '../../../shared/ui/icon.component';
import { MarkdownComponent } from '../../../shared/ui/markdown.component';
import { ChallengeView, HintView } from '../data/play.models';
import { LabFileDownload, fileSize } from '../labs/lab-file-download';
import { LabMarkdownComponent } from '../labs/lab-markdown.component';
import { categoryParts } from './category';
import { ChallengeRunnerComponent } from './challenge-runner.component';
import { RoomPlayStore } from './room-play.store';

/** One question: what to do, its files, the answer form with attempts, and hints that cost points. */
@Component({
  selector: 'app-challenge-detail',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent, TitleCasePipe, LabMarkdownComponent, MarkdownComponent, ChallengeRunnerComponent],
  templateUrl: './challenge-detail.component.html',
  styles: `
    :host { display: block; }
    .title { font-size: 22px; }
    .desc { font-size: 15px; max-width: 76ch; }
    .flag-row { flex-wrap: nowrap; align-items: stretch; }
    .flag-input { font-family: var(--font-mono); }
    .hint { padding: 14px 16px; background: var(--surface-2); }
    .hint-row { flex-wrap: nowrap; align-items: flex-start; gap: 14px; }
    .hint-icon { margin-top: 1px; color: var(--warn); }
    .hint-text { margin-top: 4px; }
    .attempt-bar > span { background: var(--warn); }
    .teammates { gap: 6px; align-items: center; }
    .plain { border: 0; background: transparent; box-shadow: none; }
    .plain > .card-body { padding: 0; }
    .dlg-head { align-items: center; text-align: center; gap: 4px; }
    .dlg-head .title { margin: 0; font-size: 21px; font-weight: 600; }
    .pts { font-size: 18px; font-weight: 600; color: var(--accent); }
    .pts.ok { color: var(--ok); }
  `,
})
export class ChallengeDetailComponent {
  protected readonly store = inject(RoomPlayStore);
  private readonly toast = inject(ToastService);
  private readonly session = inject(SessionStore);

  readonly challenge = input.required<ChallengeView>();
  /** In the board's popup: a centred header, no card around it. */
  readonly inDialog = input(false);
  /** "Postgres · joins · Easy" */
  protected readonly where = computed(() => {
    const { group, sub } = categoryParts(this.challenge().category);
    const difficulty = this.challenge().difficulty;
    return [group, sub, difficulty ? difficulty.charAt(0) + difficulty.slice(1).toLowerCase() : null].filter(Boolean).join(' · ');
  });

  private readonly files = inject(LabFileDownload);
  protected readonly environment = computed(() => this.store.overview()?.environment ?? null);
  // The API only hands the viewer their own copy, so its login is theirs to see
  protected readonly canSeeLogin = computed(() => !!this.store.overview());
  protected readonly size = fileSize;

  protected readonly kind = computed(() => this.challenge().kind ?? 'FLAG');
  protected readonly answer = signal('');
  protected readonly confirmingHint = signal<string | null>(null);
  protected readonly fmt = { ago, clock, dateTime };

  protected readonly outOfAttempts = computed(() => {
    const challenge = this.challenge();
    return !challenge.solved && !!challenge.maxAttempts && challenge.attempts >= challenge.maxAttempts;
  });
  /** A teammate's solve counts for the viewer when the lab shares solves. */
  protected readonly teamSolved = computed(() => !this.challenge().solved && this.store.sharedSolves()
    && (this.challenge().solvedByTeammates?.length ?? 0) > 0);
  /** Questions to solve before this one opens. */
  protected readonly requires = computed(() => this.challenge().requires ?? []);
  protected readonly requiresLabel = computed(() => this.requires().map(r => r.title).join(' and '));
  /** Why the lab takes no answers right now, if it does not. */
  protected readonly labBlock = computed(() => {
    const room = this.store.overview()?.room;
    if (!room) return null;
    if (room.phase === 'CLOSED') return `This lab closed ${dateTime(room.closesAt)}. Answers are no longer accepted.`;
    if (room.phase === 'UPCOMING') return `Answers open with the lab ${dateTime(room.opensAt)}.`;
    if (room.submissionsPaused) {
      return room.labState === 'PAUSED' ? 'This lab is paused. Answers open again when your instructor resumes it.'
        : 'This lab has not started. Answers open once your instructor starts it.';
    }
    return null;
  });
  protected readonly canAnswer = computed(() =>
    this.challenge().state === 'OPEN' && !this.challenge().solved && !this.teamSolved() && !this.outOfAttempts() && !this.labBlock());
  protected readonly attemptsLabel = computed(() => {
    const { attempts, maxAttempts } = this.challenge();
    return maxAttempts ? `${attempts} of ${maxAttempts} attempts used` : `${attempts} ${attempts === 1 ? 'attempt' : 'attempts'} so far`;
  });
  protected readonly attemptPct = computed(() => {
    const { attempts, maxAttempts } = this.challenge();
    return maxAttempts ? Math.min(100, Math.round((attempts / maxAttempts) * 100)) : 0;
  });
  protected readonly leftLabel = computed(() => {
    const { attempts, maxAttempts } = this.challenge();
    if (!maxAttempts) return '';
    const left = Math.max(0, maxAttempts - attempts);
    return `${left} ${left === 1 ? 'attempt' : 'attempts'} left.`;
  });
  protected readonly wrong = computed(() => this.store.wrongFor() === this.challenge().id);
  // Reloads hand in a new object for the same question; only a new id resets the form
  private readonly challengeId = computed(() => this.challenge().id);

  constructor() {
    effect(() => {
      this.challengeId();
      untracked(() => {
        this.answer.set('');
        this.confirmingHint.set(null);
      });
    });
  }

  protected download(fileId: string, name: string): void {
    const labId = this.store.roomId();
    if (labId) this.files.save(labId, fileId, name);
  }

  protected hintGated(hint: HintView): boolean {
    return !hint.unlocked && hint.unlockAfterAttempts > this.challenge().attempts;
  }

  protected hintReady(hint: HintView): boolean {
    return !hint.unlocked && !this.hintGated(hint) && this.challenge().state === 'OPEN' && !this.challenge().solved;
  }

  protected onAnswer(value: string): void {
    this.answer.set(value);
    this.store.clearAnswerError();
  }

  protected async submit(event: Event): Promise<void> {
    event.preventDefault();
    const challenge = this.challenge();
    const outcome = await this.store.submit(challenge, this.answer());
    if (outcome?.correct) {
      this.answer.set('');
      this.toast.success(`Correct. +${outcome.points} pts to ${this.session.username()}`);
    }
  }

  protected async unlock(hint: HintView): Promise<void> {
    this.confirmingHint.set(null);
    const error = await this.store.unlockHint(this.challenge(), hint);
    if (error) {
      this.toast.show(error, 'bad', 6000);
    } else {
      this.toast.success(`Hint ${hint.number} unlocked. -${hint.cost} pts`);
    }
  }
}
