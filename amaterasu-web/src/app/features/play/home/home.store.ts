import { computed, effect, inject, untracked } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { patchState, signalStore, withComputed, withHooks, withMethods, withState } from '@ngrx/signals';
import { rxMethod } from '@ngrx/signals/rxjs-interop';
import { catchError, firstValueFrom, forkJoin, map, of, pipe, switchMap, tap } from 'rxjs';
import { roomActivity } from '../../../core/room-activity';
import { AuditService } from '../../../core/services/audit.service';
import { PLAY_ACTIONS } from '../data/activity';
import { RoomsStore } from '../../../core/stores/rooms.store';
import { SessionStore } from '../../../core/stores/session.store';
import { AuditEvent } from '../../../models/audit-event.model';
import { WebsocketService } from '../../../services/websocket.service';
import { coalesced } from '../data/coalesced';
import { PlayApiService } from '../data/play-api.service';
import { RoomOverview, RoomStandings } from '../data/play.models';

interface HomeState {
  /** Overviews of the labs the user has played, by room id. */
  overviews: Record<string, RoomOverview>;
  standings: RoomStandings | null;
  activity: AuditEvent[];
  activityLoaded: boolean;
  roomsFailed: boolean;
  standingsFailed: boolean;
}

/** Room progress and team activity for Home. Provided by the page. */
export const HomeStore = signalStore(
  withState<HomeState>({ overviews: {}, standings: null, activity: [], activityLoaded: false, roomsFailed: false, standingsFailed: false }),
  withComputed(({ overviews, standings, roomsFailed, standingsFailed }, rooms = inject(RoomsStore), session = inject(SessionStore)) => ({
    /** Some lab's progress or the standings could not be loaded. */
    failed: computed(() => roomsFailed() || standingsFailed()),
    current: computed(() => {
      const room = rooms.currentRoom();
      return room?.id ? overviews()[room.id] : undefined;
    }),
    me: computed(() => standings()?.players.find(player => player.userId === session.userId())),
    teammates: computed(() => {
      // The viewer's team in the current lab
      const teamId = standings()?.players.find(player => player.userId === session.userId())?.teamId;
      return teamId ? (standings()?.players ?? []).filter(player => player.teamId === teamId) : [];
    }),
  })),
  withMethods((store, api = inject(PlayApiService), audit = inject(AuditService), rooms = inject(RoomsStore),
               session = inject(SessionStore)) => ({
    loadRooms: rxMethod<void>(pipe(
      switchMap(() => {
        const ids = rooms.playedRooms().map(room => room.id!).filter(Boolean);
        return ids.length ? forkJoin(ids.map(id => api.overview(id).pipe(catchError(() => of(null))))) : of([]);
      }),
      tap(results => {
        const overviews: Record<string, RoomOverview> = {};
        results.forEach(result => {
          if (result) overviews[result.room.id] = result;
        });
        patchState(store, { overviews, roomsFailed: results.some(result => !result) });
      }),
    )),
    loadStandings: rxMethod<void>(pipe(
      switchMap(() => {
        const roomId = rooms.currentRoom()?.id;
        return roomId ? api.standings(roomId).pipe(
          map(standings => ({ standings, standingsFailed: false })),
          catchError(() => of({ standings: store.standings(), standingsFailed: true }))) : of({ standings: null, standingsFailed: false });
      }),
      tap(result => patchState(store, result)),
    )),
    loadActivity: rxMethod<void>(pipe(
      switchMap(() => {
        // The audit log is for admins
        const teamId = session.isAdmin() ? session.teamId() : undefined;
        return teamId
          ? audit.list({ teamId, action: PLAY_ACTIONS, size: 8 }).pipe(map(page => page.content ?? []), catchError(() => of([] as AuditEvent[])))
          : of([] as AuditEvent[]);
      }),
      tap(activity => patchState(store, { activity, activityLoaded: true })),
    )),
  })),
  withMethods((store, api = inject(PlayApiService)) => {
    /** Labs with activity since their progress was last read. */
    const changed = new Set<string>();
    const refreshChanged = coalesced(async () => {
      const ids = [...changed];
      changed.clear();
      await Promise.all(ids.map(async id => {
        try {
          const overview = await firstValueFrom(api.overview(id));
          patchState(store, { overviews: { ...store.overviews(), [id]: overview }, roomsFailed: false });
        } catch {
          patchState(store, { roomsFailed: true });
        }
      }));
    });
    return {
      /** Reads one lab's progress again, after activity there. */
      refreshRoom(roomId: string): void {
        changed.add(roomId);
        void refreshChanged();
      },
    };
  }),
  withHooks({
    onInit(store, rooms = inject(RoomsStore), socket = inject(WebsocketService), session = inject(SessionStore)) {
      effect(() => {
        rooms.playedRooms();
        rooms.currentRoom();
        untracked(() => {
          store.loadRooms();
          store.loadStandings();
        });
      });
      effect(() => {
        session.teamId();
        session.isAdmin();
        untracked(() => store.loadActivity());
      });
      // Only the lab that changed, and the standings only when it is the current one
      roomActivity(socket.getMessage(), roomId => rooms.playedRooms().some(room => room.id === roomId))
        .pipe(takeUntilDestroyed())
        .subscribe(roomId => {
          store.refreshRoom(roomId);
          if (roomId === rooms.currentRoom()?.id) store.loadStandings();
        });
    },
  }),
);
