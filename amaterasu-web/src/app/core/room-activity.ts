import { Observable, asyncScheduler, filter, groupBy, map, mergeMap, throttleTime } from 'rxjs';
import { isSocketResync } from '../services/websocket.service';

/** A room's points or attempts changed (sent by the API over the socket). */
export interface RoomActivityMessage {
  type: 'roomActivity';
  roomId: string;
  /** Who answered; absent for changes to the lab itself (start, pause, stop, joins, teams). */
  userId?: string;
}

export function isRoomActivity(message: unknown): message is RoomActivityMessage {
  return !!message && typeof message === 'object' && (message as { type?: unknown }).type === 'roomActivity';
}

/**
 * Activity in the rooms `watching` accepts, per room: the first change at once, then at most one per `wait` while
 * changes keep coming, and always one after the last. After the socket reconnects it fires for every
 * watcher (with an empty room id), since changes may have been missed.
 */
export function roomActivity(messages: Observable<unknown>, watching: (roomId: string) => boolean, wait = 1000): Observable<string> {
  return messages.pipe(
    filter(message => isSocketResync(message) || (isRoomActivity(message) && watching(message.roomId))),
    map(message => (isRoomActivity(message) ? message.roomId : '')),
    // A burst in one room must not swallow a change in another
    groupBy(roomId => roomId),
    mergeMap(room => room.pipe(throttleTime(wait, asyncScheduler, { leading: true, trailing: true }))),
  );
}
