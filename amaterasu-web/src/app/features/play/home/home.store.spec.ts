import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { Subject, of, throwError } from 'rxjs';
import { AuditService } from '../../../core/services/audit.service';
import { RoomsStore } from '../../../core/stores/rooms.store';
import { SessionStore } from '../../../core/stores/session.store';
import { WebsocketService } from '../../../services/websocket.service';
import { PlayApiService } from '../data/play-api.service';
import { RoomOverview } from '../data/play.models';
import { HomeStore } from './home.store';

describe('HomeStore', () => {
  let api: jasmine.SpyObj<PlayApiService>;
  let socket: Subject<unknown>;
  const overview = (id: string, solved = 0) => ({ room: { id }, me: { solved } }) as unknown as RoomOverview;

  function create() {
    api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['overview', 'standings']);
    api.overview.and.callFake(id => of(overview(id)));
    api.standings.and.returnValue(of({ roomId: 'a', roomName: 'A', players: [], teams: [] }));
    socket = new Subject();
    TestBed.configureTestingModule({
      providers: [
        HomeStore,
        { provide: PlayApiService, useValue: api },
        { provide: AuditService, useValue: { list: () => of({ content: [] }) } },
        { provide: WebsocketService, useValue: { getMessage: () => socket.asObservable() } },
        { provide: RoomsStore, useValue: { playedRooms: signal([{ id: 'a' }, { id: 'b' }]), currentRoom: signal({ id: 'a' }) } },
        { provide: SessionStore, useValue: { userId: () => 'u1', teamId: () => null, isAdmin: () => false } },
      ],
    });
    const store = TestBed.inject(HomeStore);
    TestBed.tick();
    return store;
  }

  it('reads again only the lab that changed', async () => {
    jasmine.clock().install();
    jasmine.clock().mockDate();
    try {
      const store = create();
      expect(api.overview).toHaveBeenCalledTimes(2);
      api.overview.calls.reset();
      api.standings.calls.reset();
      api.overview.and.callFake(id => of(overview(id, 3)));
      socket.next({ type: 'roomActivity', roomId: 'b' });
      jasmine.clock().tick(5000);
      for (let i = 0; i < 5; i++) await Promise.resolve();
      expect(api.overview.calls.allArgs()).toEqual([['b']]);
      expect(api.standings).not.toHaveBeenCalled();
      expect(store.overviews()['b'].me.solved).toBe(3);
    } finally {
      jasmine.clock().uninstall();
    }
  });

  it('says when progress could not be loaded instead of showing it empty', () => {
    const store = create();
    expect(store.failed()).toBeFalse();
    api.standings.and.returnValue(throwError(() => new Error('down')));
    store.loadStandings();
    expect(store.failed()).toBeTrue();
  });
});
