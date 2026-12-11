import { ChangeDetectionStrategy, Component, effect, inject, signal, untracked } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { errorMessage } from '../../../../core/http-error';
import { dateTime } from '../../../../shared/format';
import { EmptyStateComponent } from '../../../../shared/ui/empty-state.component';
import { IconComponent } from '../../../../shared/ui/icon.component';
import { SkeletonComponent } from '../../../../shared/ui/skeleton.component';
import { LabManageApi } from './lab-manage-api.service';
import { LabSession } from './lab-manage.models';
import { ManageActions } from './manage-actions.service';

/** "45 s", "12 m", "2 h 5 m". */
export function span(seconds: number): string {
  const total = Math.max(0, Math.round(seconds));
  if (total < 60) return `${total} s`;
  const minutes = Math.floor(total / 60);
  if (minutes < 60) return `${minutes} m`;
  const hours = Math.floor(minutes / 60);
  return minutes % 60 ? `${hours} h ${minutes % 60} m` : `${hours} h`;
}

/** "by dkim", "by the schedule". */
export function byWhom(username: string | null): string {
  if (!username) return '';
  return username === 'system' ? 'by the schedule' : `by ${username}`;
}

/**
 * Every run of the lab, newest first: when, how long, who started and stopped it, and who joined, each with their
 * points and solves when it ended. Below them, resetting everyone's progress.
 */
@Component({
  selector: 'app-manage-sessions',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [EmptyStateComponent, IconComponent, SkeletonComponent],
  template: `
    <div class="stack">
      <section class="card flush" aria-label="Sessions">
        @if (sessions(); as list) {
          @for (session of list; track session.id) {
            <details class="session" [open]="!session.endedAt">
              <summary class="row between">
                <span class="stack tight">
                  <strong>Session {{ session.number }}
                    @if (!session.endedAt) {<span [class]="'chip ' + (session.paused ? 's-paused' : 's-active')"><span class="dot"></span>{{ session.paused ? 'Paused' : 'Running' }}</span>}
                  </strong>
                  <span class="small muted">{{ fmt.dateTime(session.startedAt) }} · {{ fmt.span(session.durationSeconds) }}{{ session.pausedSeconds ? ' (' + fmt.span(session.pausedSeconds) + ' paused)' : '' }}</span>
                </span>
                <span class="small muted who">
                  Started {{ fmt.byWhom(session.startedBy) }}@if (session.endedAt) {; stopped {{ fmt.byWhom(session.endedBy) }}}
                  · {{ session.players.length }} {{ session.players.length === 1 ? 'player' : 'players' }}
                </span>
              </summary>
              @if (session.players.length) {
                <div class="table-wrap" tabindex="0" role="region" [attr.aria-label]="'Players in session ' + session.number">
                  <table class="t">
                    <thead><tr><th scope="col">Player</th><th scope="col">Team</th><th scope="col">Joined</th>
                      <th scope="col" class="r">{{ session.endedAt ? 'Points at the end' : 'Points' }}</th><th scope="col" class="r">Solved</th></tr></thead>
                    <tbody>
                      @for (player of session.players; track player.userId) {
                        <tr><th scope="row">{{ player.username }}</th><td>{{ player.teamName ?? '—' }}</td>
                          <td class="small">{{ fmt.dateTime(player.joinedAt) }}</td><td class="r num">{{ player.points }}</td>
                          <td class="r num">{{ player.solved }}</td></tr>
                      }
                    </tbody>
                  </table>
                </div>
              } @else {
                <p class="small muted none">Nobody joined{{ session.endedAt ? '' : ' yet' }}.</p>
              }
            </details>
          } @empty {
            <app-empty-state icon="clock" title="No sessions yet" message="Each Start to Stop of the lab shows here, with who joined." />
          }
        } @else if (error()) {
          <app-empty-state icon="alert" title="Sessions could not be loaded" [message]="error()!" />
        } @else {
          <app-skeleton variant="rows" [count]="4" label="Loading sessions" />
        }
      </section>

      <section class="card danger-zone stack tight" aria-labelledby="dz-h">
        <h3 class="h3" id="dz-h">Danger zone</h3>
        <div class="row between">
          <p class="small muted">Clear every player's answers, points and hints and the team awards in this lab. Sessions stay.</p>
          <button type="button" class="btn sm danger reset-all" [disabled]="!actions.roomName()"
                  [attr.title]="actions.roomName() ? null : 'Waiting for the lab to load'" (click)="actions.resetAll()"><app-icon name="alert" size="sm" />Reset all progress</button>
        </div>
      </section>
    </div>
  `,
  styleUrls: ['./manage-shared.scss'],
  styles: `
    .session { border-bottom: 1px solid var(--border); }
    .session:last-child { border-bottom: 0; }
    .session summary { padding: 10px var(--pad-card); cursor: pointer; gap: 6px 12px; flex-wrap: wrap; align-items: center; }
    .session summary .chip { margin-left: 6px; }
    .session .table-wrap { padding: 0 var(--pad-card) 10px; }
    .none { padding: 0 var(--pad-card) 10px; margin: 0; }
    .danger-zone { border-color: var(--bad); }
    .danger-zone .row { gap: 8px 16px; flex-wrap: wrap; }
    .danger-zone p { margin: 0; flex: 1 1 240px; }
  `,
})
export class ManageSessionsComponent {
  private readonly api = inject(LabManageApi);
  protected readonly actions = inject(ManageActions);

  protected readonly fmt = { dateTime, span, byWhom };
  protected readonly sessions = signal<LabSession[] | null>(null);
  protected readonly error = signal<string | null>(null);

  constructor() {
    effect(() => {
      const id = this.actions.labId();
      this.actions.version();
      if (id) untracked(() => this.load(id));
    });
  }

  private async load(id: string): Promise<void> {
    try {
      const list = await firstValueFrom(this.api.sessions(id));
      if (id === this.actions.labId()) {
        this.sessions.set(list);
        this.error.set(null);
      }
    } catch (error) {
      if (!this.sessions()) this.error.set(errorMessage(error) ?? 'Check your connection and try again.');
    }
  }
}
