import { ChangeDetectionStrategy, Component, DestroyRef, computed, inject, signal } from '@angular/core';
import { DOCUMENT } from '@angular/common';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { RouterLink } from '@angular/router';
import { filter, firstValueFrom } from 'rxjs';
import { errorMessage } from '../../../core/http-error';
import { isRoomActivity } from '../../../core/room-activity';
import { isLabTrackerMessage } from '../../../core/stores/lab-trackers.store';
import { PreferencesStore } from '../../../core/theme/preferences.store';
import { RoomsStore } from '../../../core/stores/rooms.store';
import { SessionStore } from '../../../core/stores/session.store';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { WebsocketService, isSocketResync } from '../../../services/websocket.service';
import { points } from '../../../shared/format';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { EmptyStateComponent } from '../../../shared/ui/empty-state.component';
import { IconComponent } from '../../../shared/ui/icon.component';
import { PageHeaderComponent } from '../../../shared/ui/page-header.component';
import { SkeletonComponent } from '../../../shared/ui/skeleton.component';
import { StatusBadgeComponent } from '../../../shared/ui/status-badge.component';
import { coalesced } from '../data/coalesced';
import { PlayApiService } from '../data/play-api.service';
import { EnvironmentMode, EnvironmentView, LabCard } from '../data/play.models';
import { ENVIRONMENT_STATUS_META, canJoin, viewerStatus, withTrackerChange } from './environment-status';

/**
 * Every lab: its scenario in a line, whether its environment runs, and how far you got. Anyone can open
 * any lab; admins and facilitators also start and stop shared environments from here.
 */
/** How long others' activity waits before the list is read again, plus up to the jitter so open pages spread out. */
export const STALE_REFRESH_MS = 30_000;
const STALE_JITTER_MS = 10_000;

@Component({
  selector: 'app-labs-page',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [RouterLink, PageHeaderComponent, IconComponent, EmptyStateComponent, SkeletonComponent, StatusBadgeComponent],
  template: `
    <app-page-header title="Labs" subtitle="Each lab has a scenario, questions to answer and, for some, an environment to work in.">
      @if (session.canBuild()) {
        <a class="btn" routerLink="/build/labs/new"><app-icon name="plus" />Create a lab</a>
      }
    </app-page-header>

    <label class="search"><app-icon name="search" size="sm" />
      <input type="search" placeholder="Find a lab" aria-label="Find a lab" [value]="query()" (input)="query.set($any($event.target).value)"></label>

    @if (categories().length) {
      <div class="row cat-filter" role="group" aria-label="Filter by category">
        <button type="button" class="pick" [class.on]="!selected().length" [attr.aria-pressed]="!selected().length"
                (click)="clearCategories()">All <span class="pick-count num">{{ cards().length }}</span><span class="visually-hidden"> labs</span></button>
        @for (category of categories(); track category.key) {
          <button type="button" class="pick" [class.on]="selected().includes(category.key)" [attr.aria-pressed]="selected().includes(category.key)"
                  (click)="toggleCategory(category.key)">{{ category.label }} <span class="pick-count num">{{ category.count }}</span><span class="visually-hidden"> {{ category.count === 1 ? 'lab' : 'labs' }}</span></button>
        }
      </div>
    }

    @if (loading() && !cards().length) {
      <app-skeleton variant="card" [count]="3" label="Loading labs" />
    } @else if (error()) {
      <div class="banner bad" role="alert"><app-icon name="alert" /><div class="grow row between"><span>{{ error() }}</span><button type="button" class="btn sm" (click)="load()">Try again</button></div></div>
    } @else {
      @for (group of groups(); track group.key) {
      @let folded = preferences.isCollapsed()('labs:' + group.key);
      <section class="lab-group" [attr.aria-labelledby]="'lg-' + group.key">
        <button type="button" class="group-toggle" [attr.aria-expanded]="!folded" [attr.aria-controls]="'lg-body-' + group.key"
                (click)="preferences.toggleCollapsed('labs:' + group.key)">
          <app-icon name="chevronRight" size="sm" class="chev" [class.open]="!folded" />
          <h2 class="h2" [id]="'lg-' + group.key">{{ group.label }}</h2>
          <span class="count">{{ group.cards.length }}</span>
          <span class="small muted">{{ group.help }}</span>
        </button>
        @if (!folded) {
      <div class="grid wide" [id]="'lg-body-' + group.key">
        @for (card of group.cards; track card.id) {
          <article class="card stack lab" [attr.aria-label]="card.name">
            <div class="row badges">
              @if (card.view.meta; as meta) {
                <app-status-badge [tone]="meta.tone" [label]="meta.label" />
                <span class="tag">{{ modeTag(card.environmentMode) }}</span>
                @if (card.environmentMode !== 'SHARED' && card.environment!.copyLimit) {
                  <span class="tag">{{ card.environment!.copiesRunning }} of {{ card.environment!.copyLimit }} running</span>
                } @else if (card.environmentMode !== 'SHARED' && card.canRun && card.environment!.copiesRunning) {
                  <span class="tag">{{ card.environment!.copiesRunning }} running</span>
                }
              } @else {
                <span class="tag accent">No setup needed</span>
              }
            </div>
            <h3 class="h3"><a class="name" [routerLink]="['/labs', card.id]">{{ card.name }}</a></h3>
            @if (card.categories?.length) {
              <ul class="cats" role="list" aria-label="Categories">
                @for (category of card.categories; track category) { <li class="tag cat">{{ category }}</li> }
              </ul>
            }
            @if (card.summary) {
              <p class="small dim summary">{{ card.summary }}</p>
            }
            <div class="small muted">
              {{ card.questionCount }} {{ card.questionCount === 1 ? 'question' : 'questions' }} · {{ card.playerCount }} {{ card.playerCount === 1 ? 'player' : 'players' }}
            </div>
            @if (card.points || card.solved) {
              <div class="bar" aria-hidden="true"><span [style.width.%]="card.view.pct"></span></div>
              <div class="row between small muted">
                <span>{{ card.solved }} of {{ card.questionCount }} solved</span>
                <span class="num">{{ fmt.points(card.points) }} pts</span>
              </div>
            }
            <div class="grow-space"></div>
            <div class="row">
              <a class="btn sm primary" [routerLink]="['/labs', card.id]" (click)="rooms.setCurrentRoom(card.id)"><app-icon name="flask" size="sm" />Open lab</a>
              <a class="btn sm" [routerLink]="['/labs', card.id, 'scoreboard']"><app-icon name="trophy" size="sm" />Scoreboard</a>
              @if (card.canRun && card.environment; as env) {
                <span class="grow"></span>
                @if (card.environmentMode === 'SHARED' && env.canControl) {
                  @if (busy() === card.id) {
                    <button type="button" class="btn sm" disabled><app-icon name="spinner" size="sm" [spin]="true" />Working</button>
                  } @else if (card.view.status === 'RUNNING' || card.view.status === 'PAUSED') {
                    <button type="button" class="btn sm danger" (click)="stopShared(card)"><app-icon name="stop" size="sm" />Stop</button>
                  } @else if (card.view.status !== 'STARTING') {
                    <button type="button" class="btn sm" (click)="startShared(card)"><app-icon name="play" size="sm" />{{ card.view.status === 'FAILED' ? 'Start fresh' : 'Start' }}</button>
                  }
                } @else if (card.environmentMode === 'PER_TEAM' || card.environmentMode === 'PER_PLAYER') {
                  <a class="btn sm ghost" [routerLink]="['/labs', card.id]" title="Start the lab and manage its copies">Manage</a>
                }
              }
            </div>
          </article>
        }
      </div>
        }
      </section>
      }
      @if (!visible().length) {
        <section class="card">
          @if (selected().length) {
            <app-empty-state icon="flask" title="No labs in these categories"
              [message]="query() ? 'None of the labs in these categories match that name.' : 'Pick other categories, or show every lab.'">
              <button type="button" class="btn sm" (click)="clearFilters()">Clear filters</button>
            </app-empty-state>
          } @else {
            <app-empty-state icon="flask" [title]="query() ? 'No labs match' : 'No labs yet'"
              [message]="query() ? 'Try another name.' : 'Labs show here once someone creates one.'" />
          }
        </section>
      }
    }
  `,
  styles: `
    .search { margin-left: 0; flex: none; width: 100%; max-width: 420px; }
    .cat-filter { gap: 6px; margin-top: calc(var(--gap-section) * -0.5); }
    .cat-filter .pick { max-width: 100%; overflow-wrap: anywhere; text-align: left; }
    .pick-count { font-size: 11.5px; opacity: .7; }
    .cats { display: flex; flex-wrap: wrap; gap: 4px; margin: 0; padding: 0; list-style: none; }
    .cat { height: 20px; border-radius: 999px; padding: 0 8px; font-size: 11.5px; background: transparent;
      border: 1px solid var(--border-2); white-space: normal; overflow-wrap: anywhere; }
    .lab { height: 100%; }
    .lab h3 { font-size: 15.5px; margin: 0; }
    .name { color: var(--text); text-decoration: none; }
    .name:hover { text-decoration: underline; }
    .summary { margin: 0; display: -webkit-box; -webkit-line-clamp: 2; line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
    .badges { gap: 6px; }
    .grow-space { flex: 1 1 auto; }
    .lab-group { display: flex; flex-direction: column; gap: 12px; }
    .group-toggle { display: flex; align-items: baseline; gap: 10px; padding: 4px 0; border: 0; background: transparent;
      color: var(--text); font: inherit; text-align: left; cursor: pointer; }
    .group-toggle .h2 { margin: 0; }
    .group-toggle:focus-visible { outline: 2px solid var(--focus); outline-offset: 2px; border-radius: var(--radius-sm); }
    .chev { align-self: center; color: var(--text-3); transition: transform .15s; }
    .chev.open { transform: rotate(90deg); }
    .count { font-size: var(--fs-sm); color: var(--text-2); background: var(--surface-2); border-radius: 999px; padding: 1px 8px; }
  `,
  host: { class: 'content' },
})
export class LabsPage {
  protected readonly session = inject(SessionStore);
  protected readonly rooms = inject(RoomsStore);
  private readonly api = inject(PlayApiService);
  private readonly toast = inject(ToastService);
  private readonly confirm = inject(ConfirmService);

  protected readonly cards = signal<LabCard[]>([]);
  protected readonly loading = signal(true);
  protected readonly error = signal('');
  protected readonly query = signal('');
  protected readonly busy = signal('');
  protected readonly fmt = { points };
  protected readonly preferences = inject(PreferencesStore);

  /** Every category the labs use, once each ignoring case, with how many labs have it. */
  protected readonly categories = computed(() => {
    const byKey = new Map<string, { key: string; label: string; count: number }>();
    for (const card of this.cards()) {
      for (const key of new Set((card.categories ?? []).map(c => c.trim().toLowerCase()).filter(Boolean))) {
        const label = card.categories!.find(c => c.trim().toLowerCase() === key)!.trim();
        const entry = byKey.get(key) ?? { key, label, count: 0 };
        entry.count++;
        byKey.set(key, entry);
      }
    }
    return [...byKey.values()].sort((a, b) => a.label.localeCompare(b.label, undefined, { sensitivity: 'base' }));
  });

  /** The remembered categories that labs still use. */
  protected readonly selected = computed(() => {
    const known = new Set(this.categories().map(category => category.key));
    return this.preferences.labCategories().filter(key => known.has(key));
  });

  protected readonly visible = computed(() => {
    const query = this.query().trim().toLowerCase();
    const selected = new Set(this.selected());
    return this.cards()
      .filter(card => !query || `${card.name} ${card.summary}`.toLowerCase().includes(query))
      .filter(card => !selected.size || (card.categories ?? []).some(c => selected.has(c.trim().toLowerCase())))
      .map(card => {
        // A player who has not joined sees whether the lab runs, with a nudge to join
        const status = card.environment ? viewerStatus(card.environment) : null;
        const meta = status ? ENVIRONMENT_STATUS_META[status] : null;
        return {
          ...card,
          view: {
            status,
            meta: meta && canJoin(card.environment) ? { ...meta, label: 'Running · Join' } : meta,
            pct: card.questionCount ? Math.round((card.solved / card.questionCount) * 100) : 0,
          },
        };
      });
  });

  /** Running or paused (and labs with nothing to run) first, then not running, then failed; empty groups hide. */
  protected readonly groups = computed(() => {
    const of = (card: ReturnType<typeof this.visible>[number]) => {
      const status = card.view.status;
      if (status === 'FAILED') return 'failed';
      if (!status || status === 'RUNNING' || status === 'STARTING' || status === 'PAUSED') return 'active';
      return 'idle';
    };
    const sections = [
      { key: 'active', label: 'Active', help: 'Running, starting or paused, and labs with nothing to run' },
      { key: 'idle', label: 'Not running', help: 'An admin starts these' },
      { key: 'failed', label: 'Failed', help: 'The last action on these failed' },
    ];
    return sections
      .map(section => ({ ...section, cards: this.visible().filter(card => of(card) === section.key) }))
      .filter(section => section.cards.length > 0);
  });

  constructor() {
    this.load();
    const socket = inject(WebsocketService);
    // The whole list is costly to build: only the lab that changed, and others' answers only now and then
    socket.getMessage()
      .pipe(takeUntilDestroyed())
      .subscribe(message => {
        if (isSocketResync(message)) {
          void this.load();
          return;
        }
        if (!isRoomActivity(message) || !this.cards().some(card => card.id === message.roomId)) return;
        if (!message.userId) {
          this.changed.add(message.roomId);
          void this.refreshChanged();
          this.markStale();
        } else if (message.userId === this.session.userId()) {
          this.mine.add(message.roomId);
          void this.refreshChanged();
        } else {
          this.markStale();
        }
      });
    const onVisible = () => {
      if (this.pageShown() && this.stale) this.markStale();
    };
    this.document.addEventListener('visibilitychange', onVisible);
    inject(DestroyRef).onDestroy(() => {
      this.document.removeEventListener('visibilitychange', onVisible);
      if (this.staleTimer) clearTimeout(this.staleTimer);
    });
    socket.getMessage()
      .pipe(filter(isLabTrackerMessage), takeUntilDestroyed())
      .subscribe(message => {
        const tracker = new LabTracker(message.labTracker);
        const removed = message.action === 'removed';
        this.cards.update(cards => cards.map(card => {
          if (!card.environment) return card;
          const environment = withTrackerChange(card.environment, card.id, tracker, removed, card.teamId, this.session.userId());
          return environment === card.environment ? card : { ...card, environment };
        }));
      });
  }

  /** Labs in any of the picked categories show. */
  protected toggleCategory(key: string): void {
    const current = this.selected();
    this.preferences.setLabCategories(current.includes(key) ? current.filter(other => other !== key) : [...current, key]);
  }

  protected clearCategories(): void {
    this.preferences.setLabCategories([]);
  }

  protected clearFilters(): void {
    this.clearCategories();
    this.query.set('');
  }

  protected readonly load = coalesced(async () => {
    this.stale = false;
    try {
      this.cards.set(await firstValueFrom(this.api.cards()));
      this.error.set('');
    } catch (error) {
      this.error.set(errorMessage(error) ?? 'Labs could not be loaded.');
    } finally {
      this.loading.set(false);
    }
  });

  /** Labs whose run state changed since their environment was last read. */
  private readonly changed = new Set<string>();
  /** Labs where the viewer answered since their numbers were last read. */
  private readonly mine = new Set<string>();
  private readonly refreshChanged = coalesced(async () => {
    const own = [...this.mine];
    const ids = [...this.changed].filter(id => !own.includes(id));
    this.changed.clear();
    this.mine.clear();
    await Promise.all([
      ...ids.map(async id => {
        try {
          const environment = await firstValueFrom(this.api.labEnvironment(id));
          if (environment) this.setEnvironment(id, { ...environment, copies: [], servers: [] });
        } catch {
          // The card keeps what it showed; the next change reads it again
        }
      }),
      ...own.map(async id => {
        try {
          const overview = await firstValueFrom(this.api.overview(id));
          this.cards.update(cards => cards.map(card => (card.id !== id ? card : {
            ...card, points: overview.me.points, solved: overview.me.solved, playerCount: overview.playerCount,
            environment: overview.environment ? { ...overview.environment, copies: [], servers: [] } : card.environment,
          })));
        } catch {
          // As above
        }
      }),
    ]);
  });

  /** Others' answers and joins change counts on the cards: read the whole list again, at most every half minute or so. */
  private stale = false;
  private staleTimer: ReturnType<typeof setTimeout> | null = null;
  private readonly document = inject(DOCUMENT);
  private readonly pageShown = () => this.document.visibilityState !== 'hidden';

  private markStale(): void {
    this.stale = true;
    if (this.staleTimer) return;
    this.staleTimer = setTimeout(() => {
      this.staleTimer = null;
      // A hidden page waits until it is shown again
      if (this.stale && this.pageShown()) void this.load();
    }, STALE_REFRESH_MS + Math.random() * STALE_JITTER_MS);
  }

  protected modeTag(mode: EnvironmentMode): string {
    return mode === 'SHARED' ? 'Shared environment' : 'Copy per team or player';
  }

  /** Admins' and facilitators' quick Start for a shared lab. */
  protected async startShared(card: LabCard): Promise<void> {
    await this.act(card, 'start', `${card.name} is running`, `${card.name} did not start`);
  }

  protected async stopShared(card: LabCard): Promise<void> {
    const choice = await firstValueFrom(this.confirm.open({
      title: `Stop ${card.name}?`,
      message: 'The shared copy is destroyed and everyone working in it loses their progress there. To keep it, pause it from the lab page.',
      confirmLabel: 'Stop and destroy',
      typeToConfirm: card.name,
    }));
    if (choice === 'confirm') await this.act(card, 'stop', `${card.name} stopped`, `${card.name} did not stop`);
  }

  private async act(card: LabCard, action: 'start' | 'stop', done: string, failed: string): Promise<void> {
    this.busy.set(card.id);
    try {
      const result = await firstValueFrom(this.api.environmentAction(card.id, action, 'shared'));
      if (result.environment) this.setEnvironment(card.id, { ...result.environment, copies: [] });
      this.toast.success(done);
    } catch (error) {
      this.toast.error(failed, error);
    } finally {
      this.busy.set('');
    }
  }

  private setEnvironment(cardId: string, environment: EnvironmentView): void {
    this.cards.update(cards => cards.map(card => (card.id === cardId ? { ...card, environment } : card)));
  }
}
