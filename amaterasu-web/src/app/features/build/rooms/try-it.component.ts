import { ChangeDetectionStrategy, Component, DestroyRef, computed, effect, inject, input, output, signal, untracked } from '@angular/core';
import { DatePipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { firstValueFrom } from 'rxjs';
import { errorMessage } from '../../../core/http-error';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { WebsocketService } from '../../../services/websocket.service';
import { isLabTrackerMessage } from '../../../core/stores/lab-trackers.store';
import { ToastService } from '../../../shared/services/toast.service';
import { IconComponent } from '../../../shared/ui/icon.component';
import { SkeletonComponent } from '../../../shared/ui/skeleton.component';
import { StatusBadgeComponent } from '../../../shared/ui/status-badge.component';
import { ENVIRONMENT_STATUS_META } from '../../play/labs/environment-status';
import { LabAccessComponent } from '../../play/labs/lab-access.component';
import { ServiceTerminalComponent } from '../../play/labs/service-terminal.component';
import { AuthoringService, TryItView, TryQuestion } from './authoring.service';

/** "12 of 20 questions answered in a test copy". */
export function tryCounter(view: Pick<TryItView, 'answered' | 'tryable'>): string {
  return `${view.answered} of ${view.tryable} ${view.tryable === 1 ? 'question' : 'questions'} answered in a test copy`;
}

/**
 * Try it: the author's private test copy of the lab, its login and terminal as a player gets them, and every question
 * with an answer box. A correct answer ticks the question; nothing is scored and players never see the copy.
 */
@Component({
  selector: 'app-try-it',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [DatePipe, RouterLink, IconComponent, SkeletonComponent, StatusBadgeComponent, LabAccessComponent, ServiceTerminalComponent],
  template: `
    <section class="card stack" aria-labelledby="try-h">
      <div class="row between top">
        <div class="stack tight">
          <h2 class="h2" id="try-h">Try it</h2>
          <span class="small muted">Start a private copy, log in as a player would and answer each question. Players never see it, and nothing is scored.</span>
        </div>
        @if (view(); as v) {
          <span class="chip counter" [class.s-active]="v.tryable > 0 && v.answered === v.tryable" data-testid="try-counter">{{ counter() }}</span>
        }
      </div>

      @if (error(); as message) {
        <div class="banner bad" role="alert"><app-icon name="alert" /><div class="grow">{{ message }}</div>
          <button type="button" class="btn sm" (click)="load()">Try again</button></div>
      } @else if (!view()) {
        <app-skeleton variant="card" label="Loading Try it" />
      } @else {
        @let v = view()!;
        <div class="copy-box stack tight" aria-label="Test copy">
          <div class="row between">
            <div class="row tight-row">
              <strong>Test copy</strong>
              @if (v.copy; as copy) {
                <app-status-badge [tone]="statusMeta().tone" [label]="statusMeta().label" />
                @if (copy.server && running()) { <span class="small muted mono">{{ copy.server }}</span> }
                @if (copy.expiresAt && running()) { <span class="small muted">Stops at {{ copy.expiresAt | date: 'shortTime' }}</span> }
              } @else if (v.needsCopy) {
                <app-status-badge tone="off" label="Not running" />
              }
            </div>
            <div class="row tight-row">
              @if (deployed()) {
                <button type="button" class="btn sm danger stop-copy" [disabled]="acting()" (click)="stop()">
                  @if (acting() === 'stop') { <app-icon name="spinner" size="sm" [spin]="true" /> } @else { <app-icon name="stop" size="sm" /> }
                  Stop test copy</button>
              }
              @if (!running()) {
                <button type="button" class="btn sm primary start-copy" [disabled]="!!startBlocked() || !!acting()"
                        [attr.title]="startBlocked()" (click)="start()">
                  @if (acting() === 'start') { <app-icon name="spinner" size="sm" [spin]="true" /> } @else { <app-icon name="play" size="sm" /> }
                  {{ acting() === 'start' ? 'Starting' : 'Start test copy' }}</button>
              }
            </div>
          </div>
          @if (!v.needsCopy) {
            <span class="small muted reason" data-testid="try-reason">This lab has no environment. Answer the questions below to tick them; no copy is needed.</span>
          } @else if (v.blocked; as blocked) {
            <span class="small muted reason" data-testid="try-reason">{{ blocked }}.
              @if (v.environmentId) { <a [routerLink]="['/build/environments', v.environmentId]" [queryParams]="{ room: v.roomId }">Open {{ v.environmentName }}</a> }
            </span>
          } @else if (v.copy?.stale) {
            <span class="small muted reason">This copy runs the lab's old environment. Stop it and start a new one.</span>
          } @else if (!v.copy || !deployed()) {
            <span class="small muted reason">Starts on a server with room for it, apart from the players' copies. It stops on its own after its time runs out.</span>
          }
          @if (lastMessage(); as message) {
            <span class="small" [class.s-bad]="!lastOk()" role="status">{{ message }}</span>
          }
          @if (running() && tracker(); as t) {
            <app-lab-access [tracker]="t" />
            @if (v.copy?.terminal && v.copy.bastionService) {
              <div class="row">
                <button type="button" class="btn sm open-terminal" [attr.aria-pressed]="terminalOpen()" (click)="terminalOpen.set(!terminalOpen())">
                  <app-icon name="terminal" size="sm" />{{ terminalOpen() ? 'Close terminal' : 'Open terminal' }}</button>
              </div>
              @if (terminalOpen()) {
                <app-service-terminal [tracker]="t" [service]="v.copy!.bastionService!" />
              }
            }
          }
        </div>

        <div class="stack tight" role="list" aria-label="Questions">
          @for (question of v.questions; track question.id) {
            <div class="question row" role="listitem" [class.ticked]="question.ticked" [attr.data-question]="question.id">
              <span class="tick" role="img" [attr.aria-label]="question.ticked ? 'Answered in a test copy' : 'Not answered yet'">
                @if (question.ticked) { <app-icon name="check" size="sm" /> } @else { <span class="ring"></span> }</span>
              <div class="stack tight grow">
                <div class="row tight-row">
                  <strong>{{ question.title }}</strong>
                  @if (question.kind !== 'FLAG') { <span class="tag">{{ question.kind === 'CODE' ? 'Code' : 'Check' }}</span> }
                  @if (question.ticked && question.tickedAt) {
                    <span class="small muted">Answered {{ question.tickedAt | date: 'MMM d, HH:mm' }}{{ question.tickedBy ? ' by ' + question.tickedBy : '' }}</span>
                  }
                </div>
                @if (!question.tryable) {
                  <span class="small muted why">{{ question.why }}</span>
                } @else {
                  @switch (question.kind) {
                    @case ('FLAG') {
                      <form class="row nowrap answer" (submit)="$event.preventDefault(); answer(question)">
                        <input class="input grow" [attr.aria-label]="'Answer for ' + question.title" [disabled]="!!answerBlocked()"
                               [value]="drafts()[question.id] ?? ''" (input)="draft(question.id, $event)" autocomplete="off">
                        <button type="submit" class="btn sm" [disabled]="!!answerBlocked() || checking() === question.id || !(drafts()[question.id] ?? '').trim()"
                                [attr.title]="answerBlocked()">Check</button>
                      </form>
                    }
                    @case ('CODE') {
                      <textarea class="input mono code" rows="4" [attr.aria-label]="'Code for ' + question.title" [disabled]="!!answerBlocked()"
                                placeholder="The code a player would run" [value]="drafts()[question.id] ?? ''" (input)="draft(question.id, $event)"></textarea>
                      <div class="row"><button type="button" class="btn sm" [disabled]="!!answerBlocked() || checking() === question.id"
                                               [attr.title]="answerBlocked()" (click)="answer(question)">Run</button></div>
                    }
                    @case ('CHECK') {
                      <div class="row"><button type="button" class="btn sm" [disabled]="!!answerBlocked() || checking() === question.id"
                                               [attr.title]="answerBlocked()" (click)="answer(question)">Check my work</button></div>
                    }
                  }
                  @if (results()[question.id]; as result) {
                    <span class="small result" [class.s-active]="result.correct" [class.s-bad]="!result.correct" role="status">{{ result.message }}</span>
                  }
                }
              </div>
            </div>
          } @empty {
            <span class="small muted">No questions yet. Add them under Questions.</span>
          }
          @if (answerBlocked() && v.questions.length) {
            <span class="small muted" data-testid="answer-reason">{{ answerBlocked() }}.</span>
          }
        </div>
      }
    </section>
  `,
  styles: `
    :host { display: block; }
    .top { align-items: flex-start; gap: 12px; }
    .tight-row { gap: 8px; align-items: center; flex-wrap: wrap; }
    .copy-box { border: 1px solid var(--border); border-radius: 10px; padding: 12px 14px; background: var(--surface-2); }
    .question { gap: 10px; align-items: flex-start; padding: 10px 0; border-top: 1px solid var(--border); }
    .tick { color: var(--text-3); padding-top: 2px; display: inline-flex; width: 16px; justify-content: center; }
    .ring { width: 12px; height: 12px; border-radius: 50%; border: 1.5px solid currentColor; margin-top: 2px; }
    .ticked .tick { color: var(--ok); }
    .answer { gap: 8px; }
    .code { width: 100%; }
    .counter { white-space: nowrap; }
  `,
})
export class TryItComponent {
  private readonly api = inject(AuthoringService);
  private readonly toast = inject(ToastService);
  private readonly socket = inject(WebsocketService, { optional: true });

  readonly roomId = input.required<string>();
  /** Try it as it is after every load or change, for the publish step. */
  readonly changed = output<TryItView>();

  protected readonly view = signal<TryItView | null>(null);
  protected readonly error = signal('');
  protected readonly acting = signal<'start' | 'stop' | null>(null);
  protected readonly checking = signal<string | null>(null);
  protected readonly lastMessage = signal('');
  protected readonly lastOk = signal(true);
  protected readonly terminalOpen = signal(false);
  protected readonly drafts = signal<Record<string, string>>({});
  protected readonly results = signal<Record<string, { correct: boolean; message: string }>>({});

  protected readonly counter = computed(() => (this.view() ? tryCounter(this.view()!) : ''));
  protected readonly tracker = computed(() => {
    const raw = this.view()?.copy?.tracker;
    return raw ? new LabTracker(raw) : null;
  });
  protected readonly statusMeta = computed(() => ENVIRONMENT_STATUS_META[this.view()?.copy?.status ?? 'NOT_RUNNING']);
  protected readonly running = computed(() => this.view()?.copy?.status === 'RUNNING' || this.view()?.copy?.status === 'STARTING');
  /** Something is deployed for the copy: running, or failed with what it left. */
  protected readonly deployed = computed(() => !!this.view()?.copy?.server);
  protected readonly startBlocked = computed(() => {
    const view = this.view();
    if (!view) return null;
    if (!view.needsCopy) return 'This lab has no environment';
    return view.blocked;
  });
  protected readonly answerBlocked = computed(() => {
    const view = this.view();
    if (!view || !view.needsCopy) return null;
    if (view.blocked) return view.blocked;
    if (view.copy?.stale) return 'Start a test copy of the lab\'s current environment first';
    return view.copy?.status === 'RUNNING' ? null : 'Start your test copy first';
  });

  constructor() {
    effect(() => {
      const id = this.roomId();
      untracked(() => void this.load(id));
    });
    // The copy's status changes on its own when its time runs out or staff stop it
    const subscription = this.socket?.getMessage().subscribe(message => {
      if (isLabTrackerMessage(message)) {
        const tracker = new LabTracker(message.labTracker);
        if (tracker.testRoomId === this.roomId() && !this.acting()) void this.load();
      }
    });
    inject(DestroyRef).onDestroy(() => subscription?.unsubscribe());
  }

  async load(roomId = this.roomId()): Promise<void> {
    try {
      this.set(await firstValueFrom(this.api.tryIt(roomId)));
      this.error.set('');
    } catch (error) {
      this.error.set(errorMessage(error) ?? 'Try it could not be loaded.');
    }
  }

  private set(view: TryItView): void {
    this.view.set(view);
    this.changed.emit(view);
  }

  protected async start(): Promise<void> {
    await this.act('start');
  }

  protected async stop(): Promise<void> {
    this.terminalOpen.set(false);
    await this.act('stop');
  }

  private async act(action: 'start' | 'stop'): Promise<void> {
    this.acting.set(action);
    this.lastMessage.set('');
    try {
      const result = await firstValueFrom(action === 'start' ? this.api.startTestCopy(this.roomId()) : this.api.stopTestCopy(this.roomId()));
      this.set(result.view);
      this.lastOk.set(result.successful);
      this.lastMessage.set(result.successful ? '' : result.message);
      if (result.successful) this.toast.success(result.message);
    } catch (error) {
      this.lastOk.set(false);
      this.lastMessage.set(errorMessage(error) ?? (action === 'start' ? 'The test copy could not start.' : 'The test copy could not be stopped.'));
    } finally {
      this.acting.set(null);
    }
  }

  protected draft(questionId: string, event: Event): void {
    const value = (event.target as HTMLInputElement | HTMLTextAreaElement).value;
    this.drafts.update(drafts => ({ ...drafts, [questionId]: value }));
  }

  protected async answer(question: TryQuestion): Promise<void> {
    const text = this.drafts()[question.id] ?? '';
    this.checking.set(question.id);
    try {
      const result = await firstValueFrom(this.api.tryAnswer(this.roomId(), question.id,
        question.kind === 'FLAG' ? text : null, question.kind === 'CODE' ? text : null));
      this.results.update(results => ({ ...results, [question.id]: { correct: result.correct,
        message: result.correct ? 'Correct. Ticked.' : result.message || 'Not accepted' } }));
      const view = this.view();
      if (view) {
        const questions = view.questions.map(row => (row.id === question.id ? result.question : row));
        this.set({ ...view, questions, answered: questions.filter(row => row.tryable && row.ticked).length });
      }
    } catch (error) {
      this.results.update(results => ({ ...results, [question.id]: { correct: false, message: errorMessage(error) ?? 'That could not be checked.' } }));
    } finally {
      this.checking.set(null);
    }
  }
}
