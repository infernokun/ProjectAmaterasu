import { ChangeDetectionStrategy, Component, computed, effect, inject, signal, untracked } from '@angular/core';
import { MAT_DIALOG_DATA, MatDialogRef } from '@angular/material/dialog';
import { Router } from '@angular/router';
import { firstValueFrom } from 'rxjs';
import { SessionStore } from '../../../core/stores/session.store';
import { clock } from '../../../shared/format';
import { IconComponent } from '../../../shared/ui/icon.component';
import { ChallengeSolve } from '../data/play.models';
import { PlayApiService } from '../data/play-api.service';
import { ChallengeDetailComponent } from './challenge-detail.component';
import { RoomPlayStore } from './room-play.store';

export interface ChallengeDialogData {
  challengeId: string;
}

/** A question opened from the board: what to do and the answer box, and who has solved it. */
@Component({
  selector: 'app-challenge-dialog',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent, ChallengeDetailComponent],
  template: `
    <div class="tabs dlg-tabs" role="tablist" aria-label="Question">
      <button type="button" class="tab" role="tab" [class.on]="tab() === 'challenge'" [attr.aria-selected]="tab() === 'challenge'"
              (click)="tab.set('challenge')">Challenge</button>
      <button type="button" class="tab" role="tab" [class.on]="tab() === 'solves'" [attr.aria-selected]="tab() === 'solves'"
              (click)="showSolves()">{{ solveCount() }} {{ solveCount() === 1 ? 'solve' : 'solves' }}</button>
      <span class="grow"></span>
      @if (canEdit()) {
        <button type="button" class="btn sm ghost" (click)="edit()"><app-icon name="edit" size="sm" />Edit</button>
      }
      <button type="button" class="icon-btn" aria-label="Close" (click)="ref.close()"><app-icon name="close" /></button>
    </div>
    <div class="dlg-body">
      @if (challenge(); as c) {
        @if (tab() === 'challenge') {
          <app-challenge-detail [challenge]="c" [inDialog]="true" />
        } @else {
          @if (store.overview()?.room?.frozen && store.overview()?.room?.freezeAt) {
            <p class="small muted frozen">Scoreboard frozen at {{ fmt.clock(store.overview()!.room.freezeAt) }}. Later solves show once it is lifted.</p>
          }
          @if (solves(); as list) {
            @if (list.length) {
              <ol class="solves" aria-label="Solves, first first">
                @for (solve of list; track solve.place) {
                  <li class="solve" [class.me]="solve.username === session.username()">
                    <span class="num place" [class.first]="solve.place === 1">{{ solve.place }}</span>
                    <span class="who"><strong>{{ solve.username }}</strong>
                      @if (solve.teamName) {<span class="muted"> · {{ solve.teamName }}</span>}
                      @if (solve.username === session.username()) {<span class="muted"> · you</span>}</span>
                    <span class="num muted small">{{ fmt.clock(solve.solvedAt) }}</span>
                  </li>
                }
              </ol>
            } @else {
              <p class="muted empty">Nobody has solved this yet. Be the first.</p>
            }
          } @else if (solvesError()) {
            <p class="muted empty">{{ solvesError() }}</p>
          } @else {
            <p class="muted empty">Loading solves…</p>
          }
        }
      } @else {
        <p class="muted empty">This question is no longer in the lab.</p>
      }
    </div>
  `,
  styles: `
    :host { display: flex; flex-direction: column; max-height: calc(100vh - 64px); }
    .dlg-tabs { display: flex; align-items: center; gap: 18px; padding: 0 12px 0 20px; border-bottom: 1px solid var(--border); flex: none; }
    .grow { flex: 1; }
    .icon-btn { width: 36px; height: 36px; display: inline-flex; align-items: center; justify-content: center; border: 0;
      border-radius: var(--radius); background: transparent; color: var(--text-2); cursor: pointer; }
    .icon-btn:hover { background: var(--surface-2); color: var(--text); }
    .dlg-body { overflow-y: auto; padding: 18px 22px 22px; }
    .solves { list-style: none; margin: 0; padding: 0; }
    .solve { display: grid; grid-template-columns: 32px minmax(0, 1fr) auto; align-items: center; gap: 12px;
      padding: 10px 0; border-bottom: 1px solid var(--border); }
    .solve.me { background: var(--accent-soft); }
    .place { color: var(--text-3); }
    .place.first { color: var(--warn); font-weight: 600; }
    .who { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
    .empty { padding: 18px 0; margin: 0; text-align: center; }
    .frozen { margin: 0 0 6px; }
  `,
})
export class ChallengeDialogComponent {
  protected readonly store = inject(RoomPlayStore);
  protected readonly session = inject(SessionStore);
  protected readonly ref = inject(MatDialogRef<ChallengeDialogComponent>);
  private readonly data = inject<ChallengeDialogData>(MAT_DIALOG_DATA);
  private readonly api = inject(PlayApiService);
  private readonly router = inject(Router);
  protected readonly fmt = { clock };

  protected readonly tab = signal<'challenge' | 'solves'>('challenge');
  protected readonly solves = signal<ChallengeSolve[] | null>(null);
  protected readonly solvesError = signal<string | null>(null);
  protected readonly challenge = computed(() => this.store.challenges().find(c => c.id === this.data.challengeId) ?? null);
  protected readonly solveCount = computed(() => this.challenge()?.solves ?? 0);
  protected readonly canEdit = computed(() => this.session.canBuild());

  constructor() {
    // A new solve (the viewer's or anyone's) refreshes the list while it is shown
    effect(() => {
      this.solveCount();
      if (untracked(() => this.tab()) === 'solves') untracked(() => this.loadSolves());
    });
  }

  protected showSolves(): void {
    this.tab.set('solves');
    this.loadSolves();
  }

  private async loadSolves(): Promise<void> {
    const roomId = this.store.roomId();
    if (!roomId) return;
    try {
      this.solves.set(await firstValueFrom(this.api.solves(roomId, this.data.challengeId)));
      this.solvesError.set(null);
    } catch {
      this.solvesError.set('Solves could not be loaded.');
    }
  }

  protected edit(): void {
    const roomId = this.store.roomId();
    this.store.select(this.data.challengeId);
    this.ref.close({ editing: true });
    if (roomId) this.router.navigate(['/labs', roomId, 'edit']);
  }
}
