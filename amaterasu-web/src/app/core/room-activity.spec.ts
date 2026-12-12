import { fakeAsync, tick } from '@angular/core/testing';
import { Subject } from 'rxjs';
import { roomActivity } from './room-activity';

describe('roomActivity', () => {
  let socket: Subject<unknown>;
  let fired: string[];

  beforeEach(() => {
    socket = new Subject();
    fired = [];
    roomActivity(socket, roomId => roomId === 'r1').subscribe(roomId => fired.push(roomId));
  });

  const activity = (roomId = 'r1') => socket.next({ type: 'roomActivity', roomId });

  it('reloads at once for a single change, and ignores other rooms', fakeAsync(() => {
    activity('other');
    activity();
    expect(fired).toEqual(['r1']);
    tick(1000);
    expect(fired).toEqual(['r1']);
  }));

  it('keeps reloading through a steady burst, about once a second', fakeAsync(() => {
    for (let i = 0; i < 50; i++) {
      activity();
      tick(200);
    }
    expect(fired.length).toBeGreaterThanOrEqual(9);
    expect(fired.length).toBeLessThanOrEqual(11);
    tick(1000);
    const settled = fired.length;
    tick(5000);
    expect(fired.length).toBe(settled);
  }));

  it('reloads once more after the last change of a burst', fakeAsync(() => {
    activity();
    tick(100);
    activity();
    expect(fired.length).toBe(1);
    tick(1000);
    expect(fired.length).toBe(2);
  }));

  it('keeps a change in one room when another room is busy', fakeAsync(() => {
    const both: string[] = [];
    roomActivity(socket, roomId => roomId === 'r1' || roomId === 'r2').subscribe(roomId => both.push(roomId));
    activity('r1');
    tick(100);
    activity('r2');
    tick(100);
    activity('r1');
    tick(1000);
    expect(both).toEqual(['r1', 'r2', 'r1']);
  }));

  it('reloads every watcher after the socket reconnects', fakeAsync(() => {
    socket.next({ type: 'resync' });
    expect(fired).toEqual(['']);
    tick(1000);
  }));
});
