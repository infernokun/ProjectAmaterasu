import { ChangeDetectionStrategy, Component, DestroyRef, ElementRef, Injector, NgZone, afterNextRender, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { TitleCasePipe } from '@angular/common';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { ActivatedRoute, NavigationEnd, NavigationStart, Router, RouterLink, RouterOutlet } from '@angular/router';
import { MatDialog, MatDialogRef } from '@angular/material/dialog';
import { HttpErrorResponse } from '@angular/common/http';
import { firstValueFrom } from 'rxjs';
import { ApiResponse } from '../../../models/api-response.model';
import { CrumbsService } from '../../../core/crumbs.service';
import { KEEP_SCROLL, PageData } from '../../../core/page';
import { SessionStore } from '../../../core/stores/session.store';
import { PreferencesStore } from '../../../core/theme/preferences.store';
import { clock, dateTime, ordinal, points } from '../../../shared/format';
import { AnnouncementsStripComponent } from '../../../shared/ui/announcements-strip.component';
import { EmptyStateComponent } from '../../../shared/ui/empty-state.component';
import { IconComponent } from '../../../shared/ui/icon.component';
import { SkeletonComponent } from '../../../shared/ui/skeleton.component';
import { DIALOG_DEFAULTS } from '../../../shared/ui/dialog';
import { StatusBadgeComponent } from '../../../shared/ui/status-badge.component';
import { PlayApiService } from '../data/play-api.service';
import { EnvironmentActionResult, EnvironmentView } from '../data/play.models';
import { ChallengeDialogComponent, ChallengeDialogData } from '../rooms/challenge-dialog.component';
import { categoryParts } from '../rooms/category';
import { RoomPlayStore, StatusFilter } from '../rooms/room-play.store';
import { ToastService } from '../../../shared/services/toast.service';
import { ACCESS_VERSION } from './access-version';
import { LifetimeWarnings } from './copy-lifetime';
import { EnvironmentBarComponent } from './environment-bar.component';
import { ENVIRONMENT_STATUS_META, environmentStatus, trackerOf } from './environment-status';
import { LabFileDownload, fileSize } from './lab-file-download';
import { LabClockComponent } from './lab-clock.component';
import { LabLeaderboardComponent } from './lab-leaderboard.component';
import { LabMarkdownComponent } from './lab-markdown.component';
import { LAB_SPLIT, SubPage, labCrumbs, labViews } from './lab-workspace';
import { ScenarioCardComponent } from './scenario-card.component';

type Section = 'challenges' | 'scenario' | 'files' | 'leaderboard';

const DIFFICULTY_DOTS: Record<string, number> = { BEGINNER: 1, EASY: 2, MEDIUM: 3, HARD: 4, EXPERT: 5 };

/**
 * A lab: its environment, its questions as a board of tiles by category, its scenario, files and
 * leaderboard. A question opens in a popup. Sub-pages (Details, Console, Edit, Teams, Manage) open
 * beside the board on wide screens, and as a page of their own with a way back on narrow ones.
 */
@Component({
  selector: 'app-lab-page',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [RouterLink, RouterOutlet, TitleCasePipe, IconComponent, EmptyStateComponent, SkeletonComponent, StatusBadgeComponent,
    EnvironmentBarComponent, ScenarioCardComponent, LabLeaderboardComponent, LabMarkdownComponent, LabClockComponent,
    AnnouncementsStripComponent],
  providers: [RoomPlayStore, { provide: ACCESS_VERSION, useFactory: () => inject(RoomPlayStore).accessVersion }],
  templateUrl: './lab.page.html',
  styleUrl: './lab.page.scss',
  host: { class: 'content lab-workspace', '[class.split]': 'split()' },
})
export class LabPage {
  protected readonly store = inject(RoomPlayStore);
  protected readonly session = inject(SessionStore);
  private readonly crumbs = inject(CrumbsService);
  private readonly router = inject(Router);
  private readonly route = inject(ActivatedRoute);
  private readonly api = inject(PlayApiService);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);
  private readonly injector = inject(Injector);
  private readonly toast = inject(ToastService);
  private readonly lifetimeWarnings = new LifetimeWarnings();
  /** Ticks so a copy's automatic pause is announced in time. */
  private readonly clock = signal(Date.now());

  readonly labId = input.required<string>();
  /** The selected question, kept in the address so it can be shared. */
  readonly challenge = input<string>();
  /** The copy a sub-page shows, when not the viewer's own. */
  readonly copy = input<string>();
  /** A sub-page popped out to the whole page on a wide screen. */
  readonly full = input<string>();

  private readonly files = inject(LabFileDownload);
  protected readonly fmt = { clock, dateTime, ordinal, points };
  protected readonly size = fileSize;
  protected readonly keepScroll = KEEP_SCROLL;
  protected readonly statuses: { value: StatusFilter; label: string }[] = [
    { value: 'all', label: 'All' }, { value: 'open', label: 'Unsolved' }, { value: 'solved', label: 'Solved' },
  ];
  private readonly dialog = inject(MatDialog);
  private readonly preferences = inject(PreferencesStore);
  private dialogRef: MatDialogRef<ChallengeDialogComponent> | null = null;
  private dialogFor: string | null = null;
  /** The question the viewer just closed: it stays closed until the address changes, though the lab reloads meanwhile. */
  private dismissed: string | null = null;

  /** Which part of the lab shows under the environment; null until the lab loads. */
  private readonly section = signal<Section | null>(null);
  protected readonly sections = computed(() => {
    const overview = this.overview();
    if (!overview) return [];
    const list: { key: Section; label: string }[] = [{ key: 'challenges', label: `Challenges · ${overview.challenges.length}` }];
    if (overview.room.scenario || overview.room.adminScenario) list.push({ key: 'scenario', label: 'Scenario' });
    if (overview.files.length) list.push({ key: 'files', label: `Files · ${overview.files.length}` });
    list.push({ key: 'leaderboard', label: 'Leaderboard' });
    return list;
  });
  protected readonly shown = computed<Section>(() => this.section() ?? 'challenges');
  /** Staff reading their own notes instead of the players' scenario. */
  protected readonly adminView = signal(false);
  protected readonly solvedPct = computed(() => {
    const total = this.overview()?.challenges.length ?? 0;
    return total ? Math.round((this.store.solvedCount() / total) * 100) : 0;
  });
  protected readonly partsOf = categoryParts;

  /** Two panes fit. */
  protected readonly split = inject(LAB_SPLIT);
  protected readonly sub = signal<SubPage | null>(null);
  /** The sub-page takes the whole page: always on narrow screens, and when popped out. */
  protected readonly whole = computed(() => !!this.sub() && (!this.split() || !!this.full()));
  private readonly navigations = signal(0);

  protected readonly overview = computed(() => this.store.overview());
  protected readonly environment = computed(() => this.overview()?.environment ?? null);
  protected readonly envStatus = computed(() => environmentStatus(trackerOf(this.environment())));
  protected readonly envMeta = computed(() => ENVIRONMENT_STATUS_META[this.envStatus()]);
  protected readonly byline = computed(() => {
    const room = this.overview()?.room;
    if (!room) return '';
    const parts: string[] = [];
    if (room.creator) parts.push(`Created by ${room.creator}`);
    if (room.facilitators.length) parts.push(`facilitated by ${room.facilitators.join(' and ')}`);
    return parts.join(' · ');
  });
  protected readonly views = computed(() => {
    const overview = this.overview();
    if (!overview) return [];
    return labViews(overview.room.id, overview.environment, { build: this.session.canBuild(), run: overview.room.canRun });
  });
  /** Back to the questions, with the one that was open. */
  protected readonly back = computed(() => this.views()[0] ?? null);

  constructor() {
    const timer = inject(NgZone).runOutsideAngular(() => setInterval(() => this.clock.set(Date.now()), 15_000));
    inject(DestroyRef).onDestroy(() => clearInterval(timer));
    // The viewer's copy, wherever they are in the lab: a warning before it pauses on its own, and when it did
    effect(() => {
      const tracker = trackerOf(this.environment());
      const now = this.clock();
      untracked(() => this.lifetimeWarnings.check(tracker, now).forEach(message => this.toast.show(message, 'info', 10_000)));
    });
    this.sub.set(this.readSub());
    // Focus moves only for the viewer's own navigation, not on arrival
    let moved = false;
    this.router.events.pipe(takeUntilDestroyed()).subscribe(event => {
      if (event instanceof NavigationStart) moved = true;
      if (!(event instanceof NavigationEnd)) return;
      const before = this.sub();
      const now = this.readSub();
      this.sub.set(now);
      this.navigations.update(count => count + 1);
      if (moved && before?.key !== now?.key) this.focusAfterChange(!!now);
    });

    effect(() => {
      const id = this.labId();
      untracked(() => this.store.load(id));
    });
    effect(() => {
      const id = this.challenge();
      if (id) untracked(() => this.store.select(id));
    });
    // Where the lab opens follows Preferences; by default the scenario until the viewer has scored
    effect(() => {
      const overview = this.overview();
      if (!overview || untracked(() => this.section()) !== null) return;
      untracked(() => {
        const start = this.preferences.labStart();
        const scenario = !!overview.room.scenario && !this.challenge()
          && (start === 'scenario' || (start === 'auto' && !overview.me.solved));
        this.section.set(scenario ? 'scenario' : 'challenges');
        if (this.preferences.hideSolved()) this.store.setStatus('open');
      });
    });
    // ?challenge= opens that question's popup, so a question can be linked to
    effect(() => {
      const id = this.challenge() ?? null;
      const exists = !!id && !!this.store.challenges().find(challenge => challenge.id === id);
      untracked(() => this.syncDialog(exists ? id : null));
    });
    // Navigation clears the breadcrumb, so it is set again after each one
    effect(() => {
      this.navigations();
      const room = this.overview()?.room;
      const sub = this.sub();
      const copy = this.copy();
      if (room) untracked(() => this.crumbs.set(labCrumbs(room.id, room.name, sub, copy)));
    });
    // A player in a running lab arrives once per start, and again if their copy went away
    effect(() => {
      const roomId = this.overview()?.room.id;
      const environment = this.environment();
      if (roomId && environment) untracked(() => this.arrive(roomId, environment));
    });
    // /labs/<id> used to open a team's lab copy; send those addresses to the copy's page
    effect(() => {
      if (this.store.error() && !this.overview()) untracked(() => this.tryOldAddress(this.labId()));
    });
  }

  /** Starts seen, and (start, copy) pairs arrived for, so arrive never loops. */
  private readonly arrivedStarts = new Set<string>();
  private readonly arrivals = new Set<string>();

  private arrive(roomId: string, environment: EnvironmentView): void {
    if (environment.canControl || environment.labState !== 'RUNNING') return;
    const start = `${roomId}|${environment.labStartedAt ?? ''}`;
    const key = `${start}|${environment.trackerId ?? ''}`;
    const first = !this.arrivedStarts.has(start);
    if (this.arrivals.has(key) || (!first && environment.status !== 'NOT_RUNNING')) return;
    this.arrivedStarts.add(start);
    this.arrivals.add(key);
    this.api.arrive(roomId).subscribe({
      next: result => {
        if (result.environment && this.overview()?.room.id === roomId) this.store.setEnvironment(result.environment);
      },
      error: (error: unknown) => {
        const body = error instanceof HttpErrorResponse ? (error.error as ApiResponse<EnvironmentActionResult> | null) : null;
        if (body?.data?.environment && this.overview()?.room.id === roomId) this.store.setEnvironment(body.data.environment);
      },
    });
  }

  private readSub(): SubPage | null {
    const child = this.route.snapshot.firstChild;
    if (!child?.routeConfig?.path) return null;
    return { key: child.routeConfig.path.split('/')[0], title: (child.data as PageData).title };
  }

  private triedOldAddress = false;

  private async tryOldAddress(id: string): Promise<void> {
    if (this.triedOldAddress) return;
    this.triedOldAddress = true;
    const vmid = this.route.snapshot.firstChild?.paramMap.get('vmid');
    try {
      await firstValueFrom(this.api.tracker(id));
      this.router.navigate(vmid ? ['/environments', id, 'console', vmid] : ['/environments', id], { replaceUrl: true });
    } catch {
      // Not a copy either; the page shows the error
    }
  }

  protected download(fileId: string, name: string): void {
    this.files.save(this.labId(), fileId, name);
  }

  protected showSection(section: Section): void {
    this.section.set(section);
  }

  protected dotsOf(difficulty: string | null): number[] {
    return Array.from({ length: DIFFICULTY_DOTS[difficulty ?? ''] ?? 0 });
  }

  /** Opens the question's popup; the address keeps it, so Back closes it again. */
  protected pick(id: string): void {
    const item = this.store.challenges().find(challenge => challenge.id === id);
    // A question held back by its prerequisites opens to say which to solve first
    if (!item || (item.state === 'LOCKED' && !item.requires?.length)) return;
    this.store.select(id);
    this.router.navigate([], { queryParams: { challenge: id }, queryParamsHandling: 'merge', info: KEEP_SCROLL });
  }

  private syncDialog(id: string | null): void {
    if (id !== this.dismissed) this.dismissed = null;
    if (id === this.dialogFor || (id && id === this.dismissed)) return;
    this.dialogRef?.close({ replaced: true });
    this.dialogRef = null;
    this.dialogFor = id;
    if (!id) return;
    const ref = this.dialog.open<ChallengeDialogComponent, ChallengeDialogData>(ChallengeDialogComponent, {
      ...DIALOG_DEFAULTS, width: '640px', autoFocus: 'dialog', restoreFocus: true,
      data: { challengeId: id }, injector: this.injector,
    });
    this.dialogRef = ref;
    ref.afterClosed().subscribe(result => {
      if (this.dialogRef !== ref) return;
      this.dialogRef = null;
      this.dialogFor = null;
      if (!result?.replaced) this.dismissed = this.challenge() ?? null;
      // Closed by the viewer: the address drops the question; Edit moved on already
      if (!result?.editing && !result?.replaced && this.challenge()) {
        this.router.navigate([], { queryParams: { challenge: null }, queryParamsHandling: 'merge', replaceUrl: true, info: KEEP_SCROLL });
      }
    });
  }

  /** Pops a sub-page out to the whole page, or back beside the questions. */
  protected popOut(on: boolean): void {
    this.router.navigate([], { queryParams: { full: on ? 1 : null }, queryParamsHandling: 'merge', replaceUrl: true, info: KEEP_SCROLL });
  }

  /** Focus follows the pane that changed: the opened sub-page's heading, or back to the lab. */
  private focusAfterChange(opened: boolean): void {
    afterNextRender(() => {
      const root = this.host.nativeElement;
      const target = opened ? root.querySelector<HTMLElement>('#lab-pane-h')
        : this.split() ? root.querySelector<HTMLElement>('.side-pane') : root.querySelector<HTMLElement>('#lab-h');
      target?.focus({ preventScroll: true });
    }, { injector: this.injector });
  }
}
