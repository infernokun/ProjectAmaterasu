import { ChangeDetectionStrategy, Component, computed, effect, inject, input, untracked } from '@angular/core';
import { RouterLink } from '@angular/router';
import { CrumbsService } from '../../../core/crumbs.service';
import { SessionStore } from '../../../core/stores/session.store';
import { clock, initials, ordinal, points, signed } from '../../../shared/format';
import { EmptyStateComponent } from '../../../shared/ui/empty-state.component';
import { IconComponent } from '../../../shared/ui/icon.component';
import { SkeletonComponent } from '../../../shared/ui/skeleton.component';
import { categoryParts } from '../rooms/category';
import { DonutComponent, DonutSegment } from './donut.component';
import { ChartSeries, PointsChartComponent, SWATCH, SeriesTone } from './points-chart.component';
import { ScoreboardStore } from './scoreboard.store';

/** One player's standing in a room: points over time, solves by category and how they got there. */
@Component({
  selector: 'app-player-page',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [RouterLink, IconComponent, EmptyStateComponent, SkeletonComponent, PointsChartComponent, DonutComponent],
  providers: [ScoreboardStore],
  templateUrl: './player.page.html',
  styles: `
    .who { gap: 14px; flex-wrap: nowrap; }
    .donuts { display: grid; grid-template-columns: repeat(auto-fit, minmax(300px, 1fr)); gap: var(--gap-grid); }
  `,
  host: { class: 'content' },
})
export class PlayerPage {
  protected readonly store = inject(ScoreboardStore);
  private readonly session = inject(SessionStore);
  private readonly crumbs = inject(CrumbsService);

  readonly roomId = input.required<string>();
  readonly username = input.required<string>();

  protected readonly fmt = { ordinal, points, signed, initials, clock };

  constructor() {
    effect(() => {
      const id = this.roomId();
      untracked(() => this.store.load(id));
    });
    effect(() => {
      const name = this.store.standings()?.roomName;
      if (name) {
        untracked(() => this.crumbs.set([
          { label: name, link: ['/labs', this.roomId()] },
          { label: 'Scoreboard', link: ['/labs', this.roomId(), 'scoreboard'] },
          { label: this.username() },
        ]));
      }
    });
  }

  protected readonly player = computed(() => this.store.players().find(player => player.username === this.username()));
  protected readonly isYou = computed(() => this.player()?.userId === this.session.userId());

  protected readonly answers = computed<DonutSegment[]>(() => {
    const p = this.player();
    return p ? [{ label: 'Correct', value: p.solves, color: 'var(--ok)' }, { label: 'Wrong', value: p.wrongAttempts, color: 'var(--accent)' }] : [];
  });
  protected readonly accuracy = computed(() => {
    const p = this.player();
    const all = p ? p.solves + p.wrongAttempts : 0;
    return all ? Math.round((p!.solves / all) * 100) : 0;
  });
  /** "Postgres: joins" and "Postgres: JSON" count as Postgres. */
  protected readonly categorySegments = computed<DonutSegment[]>(() => {
    const grouped = new Map<string, number>();
    for (const [name, count] of Object.entries(this.player()?.solvesByCategory ?? {})) {
      const group = categoryParts(name).group;
      grouped.set(group, (grouped.get(group) ?? 0) + count);
    }
    const tones: SeriesTone[] = ['c1', 'c3', 'c4', 'c2', 'c5', 'c7', 'c8', 'c9', 'c6'];
    return [...grouped.entries()].sort((a, b) => b[1] - a[1])
      .map(([label, value], i) => ({ label, value, color: SWATCH[tones[i % tones.length]] }));
  });
  protected readonly categoryLabel = computed(() => this.categorySegments().map(s => `${s.label} ${s.value}`).join(', '));

  protected readonly series = computed<ChartSeries[]>(() => {
    const player = this.player();
    if (!player) return [];
    const toPoints = (history: { at: string; total: number }[]) =>
      history.map(point => ({ at: new Date(point.at).getTime(), total: point.total })).filter(point => !Number.isNaN(point.at));
    const lines: ChartSeries[] = [{ name: player.username, tone: 'you', points: toPoints(player.history) }];
    const leader = this.store.players()[0];
    if (leader && leader.userId !== player.userId) {
      lines.push({ name: leader.username, tone: 'o1', points: toPoints(leader.history) });
    }
    return lines;
  });
}
