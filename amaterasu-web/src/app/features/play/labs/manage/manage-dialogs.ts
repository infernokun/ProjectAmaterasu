import { ChangeDetectionStrategy, Component, computed, inject, signal } from '@angular/core';
import { MAT_DIALOG_DATA, MatDialogRef } from '@angular/material/dialog';
import { firstValueFrom } from 'rxjs';
import { errorMessage } from '../../../../core/http-error';
import { signed } from '../../../../shared/format';
import { IconComponent } from '../../../../shared/ui/icon.component';
import { TeamCredit } from '../../data/play.models';
import { LabManageApi } from './lab-manage-api.service';
import { NearMissView, PlayerCopy, PlayerStatus } from './lab-manage.models';

const MAX_REASON = 200;
const MAX_EXTRA = 100;

/** Who gets credit and for what. With a submission, the credit is for that attempt. */
export interface CreditDialogData {
  labId: string;
  teamCredit: TeamCredit;
  submissionId?: string;
  userId: string;
  username: string;
  teamName: string | null;
  questionId: string;
  questionTitle: string;
  questionPoints: number;
  answer?: string | null;
  nearMiss?: NearMissView | null;
}

/** "Near miss: wrong letter case" for a near miss; empty otherwise. */
function suggestedReason(nearMiss: NearMissView | null | undefined): string {
  return nearMiss?.reasons.length ? `Near miss: ${nearMiss.reasons.join(', ').toLowerCase()}` : '';
}

/** Gives a player credit for a question: full points by default, or a custom amount. */
@Component({
  selector: 'app-credit-dialog',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent],
  template: `
    <form class="modal" (submit)="submit($event)" aria-labelledby="cr-h" novalidate>
      <div class="row between"><h2 class="h2" id="cr-h">Give credit</h2>
        <button type="button" class="iconbtn" aria-label="Close" (click)="ref.close()"><app-icon name="close" /></button></div>
      <p class="dim">Marks <strong>{{ data.questionTitle }}</strong> solved for <strong>{{ data.username }}</strong>.
        @if (data.teamCredit === 'SHARED_SOLVES' && data.teamName) {It counts for {{ data.teamName }} too, as the lab shares solves.}</p>
      @if (data.answer) {
        <div class="stack tight">
          <span class="label">Their answer</span>
          <code class="answer">{{ data.answer }}</code>
          @if (data.nearMiss; as near) {
            <span class="small"><span class="chip s-warn">Near miss</span> {{ near.reasons.join(' · ') }}</span>
          }
        </div>
      }
      <div class="form-grid">
        <label class="check"><input type="checkbox" [checked]="custom()" (change)="custom.set($any($event.target).checked)">Custom amount</label>
        @if (custom()) {
          <label class="field"><span class="label">Points</span>
            <input class="input num" type="number" min="0" max="10000" step="1" [value]="amount()" (input)="amount.set(+$any($event.target).value)"></label>
        } @else {
          <div class="field"><span class="label">Points</span><span class="num">{{ data.questionPoints }} (the question's)</span></div>
        }
      </div>
      <label class="field"><span class="label">Reason</span>
        <input class="input" [class.err]="tried() && !reason().trim()" [value]="reason()" [attr.maxlength]="maxReason"
               (input)="reason.set($any($event.target).value)" placeholder="Shown in their points history and the audit log"></label>
      @if (error()) {
        <div class="banner bad" role="alert"><app-icon name="alert" /><div>{{ error() }}</div></div>
      }
      <div class="row end">
        <button type="button" class="btn ghost" (click)="ref.close()">Cancel</button>
        <button type="submit" class="btn primary" [disabled]="!valid() || busy()">
          @if (busy()) {<app-icon name="spinner" size="sm" [spin]="true" />}Give {{ points() }} pts</button>
      </div>
    </form>
  `,
  styles: `.modal { max-width: none; border: 0; box-shadow: none; } .answer { font-family: "IBM Plex Mono", ui-monospace, monospace; word-break: break-all; }`,
})
export class CreditDialogComponent {
  protected readonly data = inject<CreditDialogData>(MAT_DIALOG_DATA);
  protected readonly ref = inject<MatDialogRef<CreditDialogComponent, string>>(MatDialogRef);
  private readonly api = inject(LabManageApi);

  protected readonly maxReason = MAX_REASON;
  protected readonly custom = signal(false);
  protected readonly amount = signal(this.data.questionPoints);
  protected readonly reason = signal(suggestedReason(this.data.nearMiss));
  protected readonly busy = signal(false);
  protected readonly tried = signal(false);
  protected readonly error = signal('');
  protected readonly points = computed(() => (this.custom() ? this.amount() : this.data.questionPoints));
  protected readonly valid = computed(() => Number.isInteger(this.points()) && this.points() >= 0 && this.points() <= 10000
    && !!this.reason().trim());

  protected async submit(event: Event): Promise<void> {
    event.preventDefault();
    this.tried.set(true);
    if (!this.valid()) return;
    this.busy.set(true);
    this.error.set('');
    try {
      const result = await firstValueFrom(this.api.credit(this.data.labId, {
        ...(this.data.submissionId ? { submissionId: this.data.submissionId } : { userId: this.data.userId, questionId: this.data.questionId }),
        points: this.custom() ? this.amount() : null,
        reason: this.reason().trim(),
      }));
      this.ref.close(result.message);
    } catch (error) {
      this.error.set(errorMessage(error) ?? 'Credit could not be given.');
    } finally {
      this.busy.set(false);
    }
  }
}

export interface AcceptDialogData {
  labId: string;
  questionId: string;
  questionTitle: string;
  answer: string;
  submissionId?: string;
  /** How many players gave this answer, when known. */
  players?: number;
  nearMiss?: NearMissView | null;
}

/** Adds an answer as another accepted flag, optionally crediting everyone who already gave it. */
@Component({
  selector: 'app-accept-answer-dialog',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent],
  template: `
    <form class="modal" (submit)="submit($event)" aria-labelledby="ac-h" novalidate>
      <div class="row between"><h2 class="h2" id="ac-h">Accept this answer</h2>
        <button type="button" class="iconbtn" aria-label="Close" (click)="ref.close()"><app-icon name="close" /></button></div>
      <p class="dim">Adds it as another flag on <strong>{{ data.questionTitle }}</strong>, so anyone who gives it from now on solves the question.</p>
      <label class="field"><span class="label">Answer</span>
        <input class="input mono" [value]="answer()" (input)="answer.set($any($event.target).value)" maxlength="1000"></label>
      @if (data.nearMiss; as near) {
        <span class="small"><span class="chip s-warn">Near miss</span> of <code class="mono">{{ near.flag }}</code>: {{ near.reasons.join(' · ') }}</span>
      }
      <label class="check"><input type="checkbox" [checked]="caseSensitive()" (change)="caseSensitive.set($any($event.target).checked)">Letter case must match</label>
      <label class="check"><input type="checkbox" [checked]="creditExisting()" (change)="creditExisting.set($any($event.target).checked)">
        Credit everyone who already gave it{{ data.players ? ' (' + data.players + (data.players === 1 ? ' player' : ' players') + ')' : '' }}</label>
      <label class="field"><span class="label">Reason</span>
        <input class="input" [class.err]="tried() && !reason().trim()" [value]="reason()" [attr.maxlength]="maxReason"
               (input)="reason.set($any($event.target).value)" placeholder="For the audit log and, when credited, their points history"></label>
      @if (error()) {
        <div class="banner bad" role="alert"><app-icon name="alert" /><div>{{ error() }}</div></div>
      }
      <div class="row end">
        <button type="button" class="btn ghost" (click)="ref.close()">Cancel</button>
        <button type="submit" class="btn primary" [disabled]="!answer().trim() || !reason().trim() || busy()">
          @if (busy()) {<app-icon name="spinner" size="sm" [spin]="true" />}Accept answer</button>
      </div>
    </form>
  `,
  styles: `.modal { max-width: none; border: 0; box-shadow: none; }`,
})
export class AcceptAnswerDialogComponent {
  protected readonly data = inject<AcceptDialogData>(MAT_DIALOG_DATA);
  protected readonly ref = inject<MatDialogRef<AcceptAnswerDialogComponent, string>>(MatDialogRef);
  private readonly api = inject(LabManageApi);

  protected readonly maxReason = MAX_REASON;
  protected readonly answer = signal(this.data.answer.trim());
  protected readonly caseSensitive = signal(true);
  protected readonly creditExisting = signal(true);
  protected readonly reason = signal('');
  protected readonly busy = signal(false);
  protected readonly tried = signal(false);
  protected readonly error = signal('');

  protected async submit(event: Event): Promise<void> {
    event.preventDefault();
    this.tried.set(true);
    if (!this.answer().trim() || !this.reason().trim()) return;
    this.busy.set(true);
    this.error.set('');
    try {
      const result = await firstValueFrom(this.api.acceptAnswer(this.data.labId, {
        questionId: this.data.questionId,
        answer: this.answer().trim(),
        caseSensitive: this.caseSensitive(),
        creditExisting: this.creditExisting(),
        reason: this.reason().trim(),
      }));
      this.ref.close(result.message);
    } catch (error) {
      this.error.set(errorMessage(error) ?? 'The answer could not be accepted.');
    } finally {
      this.busy.set(false);
    }
  }
}

/** Resets one question for a player, or their whole lab when no question is given. */
export interface ResetDialogData {
  labId: string;
  userId: string;
  username: string;
  questionId?: string | null;
  questionTitle?: string | null;
  /** What the reset gives back or takes away, when known. */
  pointsChange?: number | null;
}

@Component({
  selector: 'app-reset-dialog',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent],
  template: `
    <form class="modal" (submit)="submit($event)" aria-labelledby="rs-h" novalidate>
      <div class="row between"><h2 class="h2" id="rs-h">{{ title }}</h2>
        <button type="button" class="iconbtn" aria-label="Close" (click)="ref.close()"><app-icon name="close" /></button></div>
      <div class="banner warn"><app-icon name="alert" /><div>
        @if (data.questionId) {
          {{ data.username }}'s answers, attempts and hints on {{ data.questionTitle }} are removed, with the points they brought
          or cost{{ data.pointsChange ? ' (' + fmt(data.pointsChange) + ' pts)' : '' }}. They can answer it again.
        } @else {
          Every answer, attempt and hint {{ data.username }} has in this lab is removed and their points go to 0. This cannot be undone.
        }
      </div></div>
      <label class="field"><span class="label">Reason</span>
        <input class="input" [value]="reason()" [attr.maxlength]="maxReason" (input)="reason.set($any($event.target).value)"
               placeholder="Shown in their points history and the audit log"></label>
      @if (!data.questionId) {
        <label class="field"><span class="label">Type {{ data.username }} to confirm</span>
          <input class="input" [value]="typed()" (input)="typed.set($any($event.target).value)" autocomplete="off"></label>
      }
      @if (error()) {
        <div class="banner bad" role="alert"><app-icon name="alert" /><div>{{ error() }}</div></div>
      }
      <div class="row end">
        <button type="button" class="btn ghost" (click)="ref.close()">Cancel</button>
        <button type="submit" class="btn danger solid" [disabled]="!ready() || busy()">
          @if (busy()) {<app-icon name="spinner" size="sm" [spin]="true" />}{{ data.questionId ? 'Reset question' : 'Reset the whole lab' }}</button>
      </div>
    </form>
  `,
  styles: `.modal { max-width: none; border: 0; box-shadow: none; }`,
})
export class ResetDialogComponent {
  protected readonly data = inject<ResetDialogData>(MAT_DIALOG_DATA);
  protected readonly ref = inject<MatDialogRef<ResetDialogComponent, string>>(MatDialogRef);
  private readonly api = inject(LabManageApi);

  protected readonly maxReason = MAX_REASON;
  protected readonly title = this.data.questionId ? `Reset ${this.data.questionTitle} for ${this.data.username}?`
    : `Reset ${this.data.username}'s progress?`;
  protected readonly reason = signal('');
  protected readonly typed = signal('');
  protected readonly busy = signal(false);
  protected readonly error = signal('');
  protected readonly fmt = signed;
  protected readonly ready = computed(() => !!this.reason().trim()
    && (!!this.data.questionId || this.typed().trim() === this.data.username));

  protected async submit(event: Event): Promise<void> {
    event.preventDefault();
    if (!this.ready()) return;
    this.busy.set(true);
    this.error.set('');
    try {
      const result = await firstValueFrom(this.api.reset(this.data.labId, {
        userId: this.data.userId, questionId: this.data.questionId ?? null, reason: this.reason().trim(),
      }));
      this.ref.close(result.message);
    } catch (error) {
      this.error.set(errorMessage(error) ?? 'Progress could not be reset.');
    } finally {
      this.busy.set(false);
    }
  }
}

/** "ana, ben and 3 others" for the people besides the player who use a copy. */
export function othersText(copy: Pick<PlayerCopy, 'others' | 'otherNames'>): string {
  const names = copy.otherNames ?? [];
  const rest = Math.max(0, copy.others - names.length);
  if (!names.length) return rest === 1 ? '1 other person' : `${rest} other people`;
  if (!rest) return names.length === 1 ? names[0] : `${names.slice(0, -1).join(', ')} and ${names[names.length - 1]}`;
  return `${names.join(', ')} and ${rest} ${rest === 1 ? 'other' : 'others'}`;
}

/** More attempts for a player on one question. */
export interface GiveAttemptsDialogData {
  labId: string;
  userId: string;
  username: string;
  questionId: string;
  questionTitle: string;
  attempts: number;
  /** The player's limit now: the question's plus any extra already given. */
  attemptLimit: number;
  lockedOut: boolean;
}

/** Gives a player more attempts on a question; their answers, hints and score stay. */
@Component({
  selector: 'app-give-attempts-dialog',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent],
  template: `
    <form class="modal" (submit)="submit($event)" aria-labelledby="ga-h" novalidate>
      <div class="row between"><h2 class="h2" id="ga-h">{{ data.lockedOut ? 'Give another try' : 'Give more attempts' }}</h2>
        <button type="button" class="iconbtn" aria-label="Close" (click)="ref.close()"><app-icon name="close" /></button></div>
      <p class="dim"><strong>{{ data.username }}</strong> has used {{ data.attempts }} of {{ data.attemptLimit }} attempts on
        <strong>{{ data.questionTitle }}</strong>{{ data.lockedOut ? ' and cannot answer it any more' : '' }}.</p>
      <label class="field"><span class="label">More attempts</span>
        <input class="input num" type="number" min="1" [attr.max]="maxExtra" step="1" [value]="extra()"
               [class.err]="tried() && !extraValid()" (input)="extra.set(+$any($event.target).value)"></label>
      <label class="field"><span class="label">Reason</span>
        <input class="input" [class.err]="tried() && !reason().trim()" [value]="reason()" [attr.maxlength]="maxReason"
               (input)="reason.set($any($event.target).value)" placeholder="For the audit log"></label>
      @if (extraValid()) {
        <div class="banner info" role="status"><app-icon name="refresh" /><div>
          {{ data.username }} gets {{ extra() }} more {{ extra() === 1 ? 'attempt' : 'attempts' }} on {{ data.questionTitle }}: {{ data.attempts }} of {{ data.attemptLimit + extra() }} used.
          Their answers, hints and score stay as they are.</div></div>
      }
      @if (error()) {
        <div class="banner bad" role="alert"><app-icon name="alert" /><div>{{ error() }}</div></div>
      }
      <div class="row end">
        <button type="button" class="btn ghost" (click)="ref.close()">Cancel</button>
        <button type="submit" class="btn primary" [disabled]="!valid() || busy()">
          @if (busy()) {<app-icon name="spinner" size="sm" [spin]="true" />}Give {{ extraValid() ? extra() : '' }} more</button>
      </div>
    </form>
  `,
  styles: `.modal { max-width: none; border: 0; box-shadow: none; }`,
})
export class GiveAttemptsDialogComponent {
  protected readonly data = inject<GiveAttemptsDialogData>(MAT_DIALOG_DATA);
  protected readonly ref = inject<MatDialogRef<GiveAttemptsDialogComponent, string>>(MatDialogRef);
  private readonly api = inject(LabManageApi);

  protected readonly maxReason = MAX_REASON;
  protected readonly maxExtra = MAX_EXTRA;
  protected readonly extra = signal(1);
  protected readonly reason = signal('');
  protected readonly busy = signal(false);
  protected readonly tried = signal(false);
  protected readonly error = signal('');
  protected readonly extraValid = computed(() => Number.isInteger(this.extra()) && this.extra() >= 1 && this.extra() <= MAX_EXTRA);
  protected readonly valid = computed(() => this.extraValid() && !!this.reason().trim());

  protected async submit(event: Event): Promise<void> {
    event.preventDefault();
    this.tried.set(true);
    if (!this.valid()) return;
    this.busy.set(true);
    this.error.set('');
    try {
      const result = await firstValueFrom(this.api.giveAttempts(this.data.labId, {
        userId: this.data.userId, questionId: this.data.questionId, extra: this.extra(), reason: this.reason().trim(),
      }));
      this.ref.close(result.message);
    } catch (error) {
      this.error.set(errorMessage(error) ?? 'The attempts could not be given.');
    } finally {
      this.busy.set(false);
    }
  }
}

/** Wipes a player's progress in the whole lab, optionally rebuilding the copy they work in. */
export interface StartOverDialogData {
  labId: string;
  userId: string;
  username: string;
  points: number;
  copy: PlayerCopy | null;
}

/** What starting over did, for the toast: a rebuild that failed is a warning. */
export interface StartOverResult {
  message: string;
  rebuildFailed: boolean;
}

@Component({
  selector: 'app-start-over-dialog',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent],
  template: `
    <form class="modal" (submit)="submit($event)" aria-labelledby="so-h" novalidate>
      <div class="row between"><h2 class="h2" id="so-h">Start {{ data.username }} over?</h2>
        <button type="button" class="iconbtn" aria-label="Close" (click)="ref.close()"><app-icon name="close" /></button></div>
      @if (data.copy; as copy) {
        <label class="check"><input type="checkbox" [checked]="rebuild()" [disabled]="!copy.deployed"
          (change)="rebuild.set($any($event.target).checked)" aria-describedby="so-copy">Also rebuild {{ copy.label }}</label>
        <p class="small dim copy-note" id="so-copy">
          @if (!copy.deployed) {
            Nothing is deployed in {{ copy.label }}, so there is nothing to rebuild.
          } @else if (copy.others) {
            Shared: {{ others(copy) }} also {{ copy.others === 1 ? 'works' : 'work' }} in it. A rebuild destroys their work inside the
            copy too; their scores stay.
          } @else {
            Only {{ data.username }} works in it{{ copy.server ? ', on ' + copy.server : '' }}.
          }
        </p>
      }
      <div class="banner warn" role="status"><app-icon name="alert" /><div>
        <ul class="what">
          <li>Every answer, attempt and hint {{ data.username }} has in this lab is removed, and their points go to 0
            ({{ fmt(-data.points) }} pts).</li>
          @if (rebuild() && data.copy; as copy) {
            <li>{{ copy.label }} is destroyed and started again fresh{{ copy.server ? ' on ' + copy.server : '' }}.</li>
          }
          <li>This cannot be undone.</li>
        </ul>
      </div></div>
      <label class="field"><span class="label">Reason</span>
        <input class="input" [value]="reason()" [attr.maxlength]="maxReason" (input)="reason.set($any($event.target).value)"
               placeholder="Shown in their points history and the audit log"></label>
      <label class="field"><span class="label">Type {{ data.username }} to confirm</span>
        <input class="input" [value]="typed()" (input)="typed.set($any($event.target).value)" autocomplete="off"></label>
      @if (error()) {
        <div class="banner bad" role="alert"><app-icon name="alert" /><div>{{ error() }}</div></div>
      }
      <div class="row end">
        <button type="button" class="btn ghost" (click)="ref.close()">Cancel</button>
        <button type="submit" class="btn danger solid" [disabled]="!ready() || busy()">
          @if (busy()) {<app-icon name="spinner" size="sm" [spin]="true" />}{{ rebuild() ? 'Start over and rebuild' : 'Start over' }}</button>
      </div>
    </form>
  `,
  styles: `
    .modal { max-width: none; border: 0; box-shadow: none; }
    .copy-note { margin: -6px 0 0 26px; }
    .what { margin: 0; padding-left: 18px; display: grid; gap: 4px; }
  `,
})
export class StartOverDialogComponent {
  protected readonly data = inject<StartOverDialogData>(MAT_DIALOG_DATA);
  protected readonly ref = inject<MatDialogRef<StartOverDialogComponent, StartOverResult>>(MatDialogRef);
  private readonly api = inject(LabManageApi);

  protected readonly maxReason = MAX_REASON;
  protected readonly fmt = signed;
  protected readonly others = othersText;
  /** On by default only for a copy nobody else works in. */
  protected readonly rebuild = signal(!!this.data.copy?.deployed && !this.data.copy.others);
  protected readonly reason = signal('');
  protected readonly typed = signal('');
  protected readonly busy = signal(false);
  protected readonly error = signal('');
  protected readonly ready = computed(() => !!this.reason().trim() && this.typed().trim() === this.data.username);

  protected async submit(event: Event): Promise<void> {
    event.preventDefault();
    if (!this.ready()) return;
    this.busy.set(true);
    this.error.set('');
    try {
      const result = await firstValueFrom(this.api.startOver(this.data.labId, {
        userId: this.data.userId, reason: this.reason().trim(), rebuildCopy: this.rebuild(),
      }));
      this.ref.close({ message: result.message, rebuildFailed: result.data?.rebuilt === false });
    } catch (error) {
      this.error.set(errorMessage(error) ?? 'Their progress could not be reset.');
    } finally {
      this.busy.set(false);
    }
  }
}

/** Removes or bans a player (status KICKED or BANNED), or lets them back in (JOINED). */
export interface PlayerStatusDialogData {
  labId: string;
  userId: string;
  username: string;
  /** Where they are now. */
  current: PlayerStatus;
  /** What staff picked: out (removed, with banning offered) or back in. */
  to: 'out' | 'in';
}

@Component({
  selector: 'app-player-status-dialog',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent],
  template: `
    <form class="modal" (submit)="submit($event)" aria-labelledby="ps-h" novalidate>
      <div class="row between"><h2 class="h2" id="ps-h">{{ title() }}</h2>
        <button type="button" class="iconbtn" aria-label="Close" (click)="ref.close()"><app-icon name="close" /></button></div>
      @if (data.to === 'out') {
        <div class="seg" role="radiogroup" aria-label="Remove or ban">
          <button type="button" role="radio" [class.on]="choice() === 'KICKED'" [attr.aria-checked]="choice() === 'KICKED'"
                  [disabled]="data.current === 'KICKED'" (click)="choice.set('KICKED')">Remove</button>
          <button type="button" role="radio" [class.on]="choice() === 'BANNED'" [attr.aria-checked]="choice() === 'BANNED'"
                  (click)="choice.set('BANNED')">Ban</button>
        </div>
      }
      <div class="banner" [class.warn]="data.to === 'out'" [class.info]="data.to === 'in'" role="status">
        <app-icon [name]="data.to === 'out' ? 'alert' : 'check'" /><div>
        <ul class="what">
          @if (data.to === 'in') {
            <li>{{ data.username }} can answer, unlock hints and reach the lab's copies again.</li>
            <li>They are back on the scoreboard with the points they had.</li>
          } @else {
            <li>{{ data.username }} can no longer answer, unlock hints, run checks or reach the lab's copies.</li>
            <li>They leave the public scoreboard; you still see them here. Their points are kept.</li>
            @if (choice() === 'BANNED') {
              <li>Banned: they cannot be put on one of this lab's teams until the ban is lifted.</li>
            } @else {
              <li>You can let them back in from the player list.</li>
            }
          }
        </ul>
      </div></div>
      <label class="field"><span class="label">Reason</span>
        <input class="input" [class.err]="tried() && !reason().trim()" [value]="reason()" [attr.maxlength]="maxReason"
               (input)="reason.set($any($event.target).value)" placeholder="For the audit log"></label>
      @if (error()) {
        <div class="banner bad" role="alert"><app-icon name="alert" /><div>{{ error() }}</div></div>
      }
      <div class="row end">
        <button type="button" class="btn ghost" (click)="ref.close()">Cancel</button>
        <button type="submit" class="btn" [class.primary]="data.to === 'in'" [class.danger]="data.to === 'out'" [class.solid]="data.to === 'out'"
                [disabled]="!reason().trim() || busy()">
          @if (busy()) {<app-icon name="spinner" size="sm" [spin]="true" />}{{ action() }}</button>
      </div>
    </form>
  `,
  styles: `
    .modal { max-width: none; border: 0; box-shadow: none; }
    .what { margin: 0; padding-left: 18px; display: grid; gap: 4px; }
    .seg { align-self: flex-start; }
  `,
})
export class PlayerStatusDialogComponent {
  protected readonly data = inject<PlayerStatusDialogData>(MAT_DIALOG_DATA);
  protected readonly ref = inject<MatDialogRef<PlayerStatusDialogComponent, string>>(MatDialogRef);
  private readonly api = inject(LabManageApi);

  protected readonly maxReason = MAX_REASON;
  protected readonly choice = signal<'KICKED' | 'BANNED'>(this.data.current === 'KICKED' ? 'BANNED' : 'KICKED');
  protected readonly reason = signal('');
  protected readonly busy = signal(false);
  protected readonly tried = signal(false);
  protected readonly error = signal('');
  protected readonly status = computed<PlayerStatus>(() => (this.data.to === 'in' ? 'JOINED' : this.choice()));
  protected readonly title = computed(() => {
    if (this.data.to === 'in') return `Let ${this.data.username} back in?`;
    return this.choice() === 'BANNED' ? `Ban ${this.data.username} from this lab?` : `Remove ${this.data.username} from this lab?`;
  });
  protected readonly action = computed(() => (this.data.to === 'in'
    ? (this.data.current === 'BANNED' ? 'Lift ban' : 'Let back in')
    : this.choice() === 'BANNED' ? 'Ban' : 'Remove'));

  protected async submit(event: Event): Promise<void> {
    event.preventDefault();
    this.tried.set(true);
    if (!this.reason().trim()) return;
    this.busy.set(true);
    this.error.set('');
    try {
      const result = await firstValueFrom(this.api.setStatus(this.data.labId, this.data.userId, this.status(), this.reason().trim()));
      this.ref.close(result.message);
    } catch (error) {
      this.error.set(errorMessage(error) ?? 'Their place in the lab could not be changed.');
    } finally {
      this.busy.set(false);
    }
  }
}

/** Resets everyone's progress in the lab. */
export interface ResetAllDialogData {
  labId: string;
  roomName: string;
}

@Component({
  selector: 'app-reset-all-dialog',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent],
  template: `
    <form class="modal" (submit)="submit($event)" aria-labelledby="ra-h" novalidate>
      <div class="row between"><h2 class="h2" id="ra-h">Reset all progress in {{ data.roomName }}?</h2>
        <button type="button" class="iconbtn" aria-label="Close" (click)="ref.close()"><app-icon name="close" /></button></div>
      <div class="banner warn"><app-icon name="alert" /><div>
        Every player's answers, attempts and hints in this lab are removed, everyone's points go to 0 and team awards are removed.
        Players keep their place in the lab, and past sessions stay. This cannot be undone.
      </div></div>
      <label class="field"><span class="label">Reason</span>
        <input class="input reason" [value]="reason()" [attr.maxlength]="maxReason" (input)="reason.set($any($event.target).value)"
               placeholder="Shown in everyone's points history and the audit log"></label>
      <label class="field"><span class="label">Type {{ data.roomName }} to confirm</span>
        <input class="input typed" [value]="typed()" (input)="typed.set($any($event.target).value)" autocomplete="off"></label>
      @if (error()) {
        <div class="banner bad" role="alert"><app-icon name="alert" /><div>{{ error() }}</div></div>
      }
      <div class="row end">
        <button type="button" class="btn ghost" (click)="ref.close()">Cancel</button>
        <button type="submit" class="btn danger solid" [disabled]="!ready() || busy()">
          @if (busy()) {<app-icon name="spinner" size="sm" [spin]="true" />}Reset all progress</button>
      </div>
    </form>
  `,
  styles: `.modal { max-width: none; border: 0; box-shadow: none; }`,
})
export class ResetAllDialogComponent {
  protected readonly data = inject<ResetAllDialogData>(MAT_DIALOG_DATA);
  protected readonly ref = inject<MatDialogRef<ResetAllDialogComponent, string>>(MatDialogRef);
  private readonly api = inject(LabManageApi);

  protected readonly maxReason = MAX_REASON;
  protected readonly reason = signal('');
  protected readonly typed = signal('');
  protected readonly busy = signal(false);
  protected readonly error = signal('');
  protected readonly ready = computed(() => !!this.data.roomName && !!this.reason().trim() && this.typed().trim() === this.data.roomName);

  protected async submit(event: Event): Promise<void> {
    event.preventDefault();
    if (!this.ready()) return;
    this.busy.set(true);
    this.error.set('');
    try {
      const result = await firstValueFrom(this.api.resetAll(this.data.labId, this.reason().trim()));
      this.ref.close(result.message);
    } catch (error) {
      this.error.set(errorMessage(error) ?? 'Progress could not be reset.');
    } finally {
      this.busy.set(false);
    }
  }
}
