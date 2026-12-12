import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { MatDialog } from '@angular/material/dialog';
import { Router, RouterLink } from '@angular/router';
import { takeUntilDestroyed, toSignal } from '@angular/core/rxjs-interop';
import { catchError, filter, firstValueFrom, map, merge, of, throttleTime } from 'rxjs';
import { isRoomActivity } from '../../../core/room-activity';
import { isLabTrackerMessage } from '../../../core/stores/lab-trackers.store';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { WebsocketService, isSocketResync } from '../../../services/websocket.service';
import { Room } from '../../../models/ctf/room.model';
import { RoomService } from '../../../services/ctf/room.service';
import { CrumbsService } from '../../../core/crumbs.service';
import { RoomsStore } from '../../../core/stores/rooms.store';
import { SessionStore } from '../../../core/stores/session.store';
import { ago, clock, signed } from '../../../shared/format';
import { ToastService } from '../../../shared/services/toast.service';
import { AnnouncementComposeComponent } from '../../../shared/ui/announcement-compose.component';
import { DIALOG_DEFAULTS } from '../../../shared/ui/dialog';
import { EmptyStateComponent } from '../../../shared/ui/empty-state.component';
import { IconComponent } from '../../../shared/ui/icon.component';
import { SkeletonComponent } from '../../../shared/ui/skeleton.component';
import { PlayApiService } from '../../play/data/play-api.service';
import { EnvironmentCopy, EnvironmentView, FeedKind } from '../../play/data/play.models';
import { CopyRebuild } from '../../play/labs/copy-rebuild';
import { ENVIRONMENT_STATUS_META } from '../../play/labs/environment-status';
import { LabRunComponent } from '../../play/labs/lab-run.component';
import { ManageControlsComponent } from '../../play/labs/manage/manage-controls.component';
import { AwardDialogComponent, AwardDialogData, AwardResult } from './award-dialog.component';
import { FeedFilter, LiveStore } from './live.store';

/** The facilitator's live event view: what needs attention, every team's labs, challenge health and the feed. */
@Component({
  selector: 'app-live-page',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [RouterLink, IconComponent, EmptyStateComponent, SkeletonComponent, ManageControlsComponent, AnnouncementComposeComponent, LabRunComponent],
  providers: [LiveStore],
  templateUrl: './live.page.html',
  styleUrl: './live.page.scss',
  host: { class: 'content' },
})
export class LivePage {
  protected readonly store = inject(LiveStore);
  protected readonly rooms = inject(RoomsStore);
  protected readonly session = inject(SessionStore);
  private readonly dialog = inject(MatDialog);
  private readonly toast = inject(ToastService);
  private readonly router = inject(Router);
  private readonly crumbs = inject(CrumbsService);
  private readonly playApi = inject(PlayApiService);
  private readonly rebuilder = inject(CopyRebuild);

  /** ?room= picks the room; otherwise the current room, then the first one. */
  readonly room = input<string>();

  protected readonly fmt = { ago, clock, signed };
  protected readonly composing = signal(false);
  protected readonly statusMeta = ENVIRONMENT_STATUS_META;
  /** The lab's environment: its run controls and copies; null without one. */
  protected readonly environment = signal<EnvironmentView | null>(null);
  protected readonly copies = computed<EnvironmentCopy[]>(() => this.environment()?.copies ?? []);
  /** Copies being rebuilt, by target. */
  protected readonly rebuilding = signal<ReadonlySet<string>>(new Set());
  protected readonly filters: { value: FeedFilter; label: string }[] = [
    { value: 'all', label: 'All' }, { value: 'SOLVE', label: 'Solves' }, { value: 'HINT', label: 'Hints' }, { value: 'AWARD', label: 'Awards' },
  ];

  /** Rooms this person may run; null while loading. */
  protected readonly runnable = toSignal(inject(RoomService).getFacilitatedRooms().pipe(
    map(response => (response.data ?? []).map(room => new Room(room))),
    catchError(() => of([] as Room[])),
  ), { initialValue: null });
  protected readonly runRooms = computed(() => this.runnable() ?? []);

  protected readonly roomId = computed(() => {
    const allowed = new Set(this.runRooms().map(room => room.id));
    return [this.room(), this.rooms.currentRoom()?.id, this.runRooms()[0]?.id].find(id => !!id && allowed.has(id)) ?? null;
  });

  constructor() {
    this.rooms.load();
    effect(() => {
      const id = this.roomId();
      if (id) untracked(() => this.store.load(id));
    });
    effect(() => {
      const id = this.roomId();
      if (id) untracked(() => this.loadCopies(id));
    });
    // Copies follow this lab's tracker changes and its activity (a lab-wide start, pause or stop), at most once a second
    // through a burst; tracker changes in other labs are ignored
    const socket = inject(WebsocketService);
    merge(
      socket.getMessage().pipe(filter(isLabTrackerMessage), filter(message => this.ours(message.labTracker))),
      socket.getMessage().pipe(filter(isRoomActivity), filter(message => message.roomId === this.roomId())),
      // Changes may have been missed while the socket was down
      socket.getMessage().pipe(filter(isSocketResync)),
    ).pipe(throttleTime(1000, undefined, { leading: true, trailing: true }), takeUntilDestroyed())
      .subscribe(() => {
        const id = this.roomId();
        if (id) void this.loadCopies(id);
      });
    effect(() => {
      const name = this.store.live()?.roomName;
      if (name) untracked(() => this.crumbs.set([{ label: 'Run' }, { label: name }]));
    });
  }

  protected readonly feedTone = (kind: FeedKind) => (kind === 'SOLVE' ? 's-active' : kind === 'HINT' ? 's-warn' : 's-accent');
  protected readonly solveRate = (solves: number) => {
    const players = this.store.live()?.playerCount ?? 0;
    return players ? Math.round((solves / players) * 100) : 0;
  };

  protected pickRoom(id: string): void {
    this.router.navigate([], { queryParams: { room: id }, replaceUrl: true });
  }

  protected async rebuild(copy: EnvironmentCopy): Promise<void> {
    const id = this.roomId();
    if (!id) return;
    const result = await this.rebuilder.run(id, { target: copy.target, label: copy.label, server: copy.server, members: copy.members },
      running => this.markRebuilding(copy.target, running));
    if (result?.environment) this.environment.set(result.environment);
  }

  private markRebuilding(target: string, running: boolean): void {
    this.rebuilding.update(set => {
      const next = new Set(set);
      if (running) next.add(target);
      else next.delete(target);
      return next;
    });
  }

  /** A tracker of this lab: its shared copy, one of its copies, or a copy of its environment. */
  private ours(raw: unknown): boolean {
    const tracker = new LabTracker(raw);
    const environment = this.environment();
    return (!!tracker.roomId && tracker.roomId === this.roomId())
      || (!!environment && ((!!tracker.labStarted?.id && tracker.labStarted.id === environment.labId)
        || !!environment.copies?.some(copy => !!copy.trackerId && copy.trackerId === tracker.id)));
  }

    private async loadCopies(id: string): Promise<void> {
    try {
      const environment = await firstValueFrom(this.playApi.labEnvironment(id));
      if (id === this.roomId()) this.environment.set(environment);
    } catch {
      if (id === this.roomId()) this.environment.set(null);
    }
  }

  protected async openAward(): Promise<void> {
    const live = this.store.live();
    if (!live) return;
    const result = await firstValueFrom(this.dialog.open<AwardDialogComponent, AwardDialogData, AwardResult>(AwardDialogComponent, {
      ...DIALOG_DEFAULTS,
      width: '520px',
      data: { roomId: live.roomId, roomName: live.roomName, players: live.players },
    }).afterClosed());
    if (result) {
      this.toast.success(`${signed(result.points)} pts to ${result.username}`);
      this.store.reloadLive();
    }
  }
}
