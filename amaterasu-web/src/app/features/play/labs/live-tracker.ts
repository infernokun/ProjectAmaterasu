import { WritableSignal, inject } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { filter } from 'rxjs';
import { isLabTrackerMessage } from '../../../core/stores/lab-trackers.store';
import { LabStatus } from '../../../enums/lab-status.enum';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { WebsocketService } from '../../../services/websocket.service';
import type { RoomPlayStore } from '../rooms/room-play.store';
import { trackerOf, withTrackerChange } from './environment-status';

type Lab = InstanceType<typeof RoomPlayStore>;

/** A copy as the lab around a page keeps it live: the viewer's own, or, for staff, one of its copies. */
export function trackerInLab(lab: Lab | null | undefined, id: string): LabTracker | null {
  const environment = lab?.overview()?.environment;
  if (!environment) return null;
  if (environment.trackerId === id) return trackerOf(environment);
  const copy = environment.copies?.find(candidate => candidate.trackerId === id);
  return copy?.tracker ? new LabTracker(copy.tracker) : null;
}

/** Puts a copy's newer state (after Extend or Refresh) into the lab; false when the lab does not hold it. */
export function updateInLab(lab: Lab | null | undefined, tracker: LabTracker): boolean {
  const environment = lab?.overview()?.environment;
  const roomId = lab?.roomId();
  if (!lab || !environment || !roomId || !tracker.id || !trackerInLab(lab, tracker.id)) return false;
  lab.setEnvironment(withTrackerChange(environment, roomId, tracker, false, null));
  return true;
}

/** Keeps a copy fetched on its own up to date from the socket. Call from a constructor. */
export function followFetched(fetched: WritableSignal<LabTracker | null>): void {
  inject(WebsocketService).getMessage()
    .pipe(filter(isLabTrackerMessage), takeUntilDestroyed())
    .subscribe(message => {
      const tracker = new LabTracker(message.labTracker);
      if (!tracker.id || tracker.id !== fetched()?.id) return;
      if (message.action === 'removed') tracker.labStatus = LabStatus.DELETED;
      fetched.set(tracker);
    });
}
