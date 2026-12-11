import { categoryParts } from './category';
import { computed, inject } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { patchState, signalStore, withComputed, withHooks, withMethods, withState } from '@ngrx/signals';
import { filter, firstValueFrom } from 'rxjs';
import { errorMessage } from '../../../core/http-error';
import { roomActivity } from '../../../core/room-activity';
import { isLabTrackerMessage } from '../../../core/stores/lab-trackers.store';
import { RoomsStore } from '../../../core/stores/rooms.store';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { SessionStore } from '../../../core/stores/session.store';
import { WebsocketService } from '../../../services/websocket.service';
import { coalesced } from '../data/coalesced';
import { PlayApiService } from '../data/play-api.service';
import { ChallengeView, EnvironmentView, HintView, RoomOverview, RunResult } from '../data/play.models';
import { environmentStatus, trackerOf, withTrackerChange } from '../labs/environment-status';
import { clockOffset } from '../labs/lab-clock';

export type StatusFilter = 'all' | 'open' | 'solved';

interface RoomPlayState {
  roomId: string | null;
  overview: RoomOverview | null;
  loading: boolean;
  error: string | null;
  selectedId: string | null;
  category: string;
  status: StatusFilter;
  search: string;
  submitting: boolean;
  /** The last wrong answer's challenge, so its banner shows until the player types again. */
  wrongFor: string | null;
  answerError: string | null;
  hintBusy: string | null;
  /** Bumped when the viewer's copy changes on the server, so its login is read again. */
  accessVersion: number;
  /** How far the server's clock is ahead of this one (ms), for countdowns. */
  clockOffset: number;
}

export interface SubmitOutcome {
  correct: boolean;
  points: number;
}

/** One lab as a player sees it. Provided by the lab page. */
export const RoomPlayStore = signalStore(
  withState<RoomPlayState>({
    roomId: null, overview: null, loading: false, error: null, selectedId: null, category: 'All', status: 'all', search: '',
    submitting: false, wrongFor: null, answerError: null, hintBusy: null, accessVersion: 0, clockOffset: 0,
  }),
  withComputed(({ overview, selectedId, category, status, search }) => {
    // With shared solves a teammate's solve counts for the viewer too
    const shared = computed(() => overview()?.room.teamCredit === 'SHARED_SOLVES');
    const done = (challenge: ChallengeView) => challenge.solved || (shared() && (challenge.solvedByTeammates?.length ?? 0) > 0);
    const challenges = computed(() => (overview()?.challenges ?? []).map(challenge => ({ ...challenge, done: done(challenge) })));
    const categories = computed(() => ['All', ...new Set(challenges().map(challenge => categoryParts(challenge.category).group))]);
    const visible = computed(() => {
      const words = search().trim().toLowerCase();
      return challenges().filter(challenge =>
        (category() === 'All' || categoryParts(challenge.category).group === category())
        && (status() === 'all' || (status() === 'solved' ? challenge.done : !challenge.done))
        && (!words || `${challenge.title} ${challenge.category} ${challenge.description ?? ''}`.toLowerCase().includes(words)));
    });
    // "Postgres: joins" is the Postgres heading with a joins tile
    const groups = computed(() => categories().slice(1)
      .map(name => {
        const inGroup = challenges().filter(challenge => categoryParts(challenge.category).group === name);
        return {
          name,
          total: inGroup.length,
          done: inGroup.filter(challenge => challenge.done).length,
          points: inGroup.reduce((sum, challenge) => sum + challenge.points, 0),
          items: visible().filter(challenge => categoryParts(challenge.category).group === name),
        };
      })
      .filter(group => group.items.length > 0));
    const selected = computed<(ChallengeView & { done: boolean }) | undefined>(() =>
      challenges().find(challenge => challenge.id === selectedId()) ?? visible()[0] ?? challenges()[0]);
    return {
      challenges,
      /** The question whose popup is open; null when none is. */
      openChallenge: computed(() => challenges().find(challenge => challenge.id === selectedId()) ?? null),
      categories,
      groups,
      selected,
      solvedCount: computed(() => challenges().filter(challenge => challenge.done).length),
      sharedSolves: shared,
    };
  }),
  withMethods((store, api = inject(PlayApiService), session = inject(SessionStore), rooms = inject(RoomsStore)) => {
    // One at a time, so a reply that started before an answer was saved never lands after a newer one
    const reload = coalesced(async () => {
      const roomId = store.roomId();
      if (!roomId) return;
      try {
        const overview = await firstValueFrom(api.overview(roomId));
        if (store.roomId() === roomId) {
          patchState(store, { overview, error: null, clockOffset: clockOffset(overview.room.serverTime) });
        }
      } catch (error) {
        if (store.roomId() === roomId) patchState(store, { error: errorMessage(error) ?? 'This room could not be loaded.' });
      }
    });

    return {
      reload,
      async load(roomId: string): Promise<void> {
        if (store.roomId() === roomId && store.overview()) return;
        patchState(store, { roomId, overview: null, loading: true, error: null, wrongFor: null, answerError: null });
        await reload();
        patchState(store, { loading: false });
        if (store.overview()) {
          rooms.setCurrentRoom(roomId);
        }
      },
      /** The environment after an action, or a live change to it. */
      setEnvironment(environment: EnvironmentView | null): void {
        const overview = store.overview();
        if (overview && overview.environment !== environment) {
          patchState(store, { overview: { ...overview, environment } });
        }
      },
      select(id: string): void {
        patchState(store, { selectedId: id, wrongFor: null, answerError: null });
      },
      setCategory(category: string): void {
        patchState(store, { category });
      },
      setStatus(status: StatusFilter): void {
        patchState(store, { status });
      },
      setSearch(search: string): void {
        patchState(store, { search });
      },
      clearAnswerError(): void {
        if (store.wrongFor() || store.answerError()) patchState(store, { wrongFor: null, answerError: null });
      },
      async submit(challenge: ChallengeView, flag: string): Promise<SubmitOutcome | null> {
        const roomId = store.roomId();
        if (!roomId || !flag.trim()) return null;
        patchState(store, { submitting: true, wrongFor: null, answerError: null });
        try {
          const result = await firstValueFrom(api.submitFlag(roomId, challenge.id, flag.trim()));
          if (!result.correct) patchState(store, { wrongFor: challenge.id });
          await reload();
          return { correct: !!result.correct, points: challenge.points };
        } catch (error) {
          patchState(store, { answerError: errorMessage(error) ?? 'That flag could not be checked. Try again.' });
          return null;
        } finally {
          patchState(store, { submitting: false });
        }
      },
      /** Runs the lab's checker for a CODE or CHECK question; null when it could not judge (answerError says why). */
      async run(challenge: ChallengeView, code: string | null): Promise<RunResult | null> {
        const roomId = store.roomId();
        if (!roomId) return null;
        patchState(store, { submitting: true, wrongFor: null, answerError: null });
        try {
          const result = await firstValueFrom(api.run(roomId, challenge.id, code));
          await reload();
          return result;
        } catch (error) {
          patchState(store, { answerError: errorMessage(error) ?? 'The checker could not be reached. Try again.' });
          return null;
        } finally {
          patchState(store, { submitting: false });
        }
      },
      async unlockHint(challenge: ChallengeView, hint: HintView): Promise<string | null> {
        const roomId = store.roomId();
        const userId = session.userId();
        if (!roomId || !userId) return 'Sign in again to unlock hints.';
        patchState(store, { hintBusy: hint.id });
        try {
          await firstValueFrom(api.unlockHint(roomId, userId, challenge.id, hint.id));
          await reload();
          return null;
        } catch (error) {
          return errorMessage(error) ?? 'The hint could not be unlocked.';
        } finally {
          patchState(store, { hintBusy: null });
        }
      },
    };
  }),
  withHooks({
    onInit(store, socket = inject(WebsocketService), session = inject(SessionStore)) {
      roomActivity(socket.getMessage(), roomId => roomId === store.roomId())
        .pipe(takeUntilDestroyed())
        .subscribe(() => store.reload());
      socket.getMessage()
        .pipe(filter(isLabTrackerMessage), takeUntilDestroyed())
        .subscribe(message => {
          const overview = store.overview();
          if (!overview?.environment) return;
          const tracker = new LabTracker(message.labTracker);
          // A team login's password rotates when a member leaves
          if (tracker.id && tracker.id === overview.environment.trackerId) {
            patchState(store, { accessVersion: store.accessVersion() + 1 });
          }
          const before = overview.environment;
          const next = withTrackerChange(before, overview.room.id, tracker, message.action === 'removed', overview.me.teamId, session.userId());
          store.setEnvironment(next);
          // The viewer's copy left the line or paused with the lab: its place in line and the lab's state moved too
          if (next !== before && environmentStatus(trackerOf(next)) !== environmentStatus(trackerOf(before))) void store.reload();
        });
    },
  }),
);

export { categoryParts };
