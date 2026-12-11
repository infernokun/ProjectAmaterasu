import { TestBed } from '@angular/core/testing';
import { Subject, of } from 'rxjs';
import { LabStatus } from '../../enums/lab-status.enum';
import { LabTracker } from '../../models/lab/lab-tracker.model';
import { AuthService } from '../../services/auth.service';
import { LabTrackerService } from '../../services/lab/lab-tracker.service';
import { WebsocketService } from '../../services/websocket.service';
import { FakeAuthService } from '../../testing/fake-auth';
import { LabTrackersStore } from './lab-trackers.store';

describe('LabTrackersStore', () => {
  let auth: FakeAuthService;
  let socket: Subject<unknown>;
  let trackerService: jasmine.SpyObj<LabTrackerService>;

  const tracker = (id: string, status: LabStatus, teamId = 't1') =>
    new LabTracker({ id, labStatus: status, labOwner: { id: teamId }, labStarted: { name: id } });

  beforeEach(() => {
    auth = new FakeAuthService();
    socket = new Subject();
    trackerService = jasmine.createSpyObj<LabTrackerService>('LabTrackerService', ['getMyLabTrackers', 'getMyTeamIds']);
    trackerService.getMyLabTrackers.and.returnValue(of([tracker('a', LabStatus.ACTIVE), tracker('b', LabStatus.PAUSED)]));
    trackerService.getMyTeamIds.and.returnValue(of(['t1', 'lab-team']));
    TestBed.configureTestingModule({
      providers: [
        { provide: AuthService, useValue: auth },
        { provide: LabTrackerService, useValue: trackerService },
        { provide: WebsocketService, useValue: { getMessage: () => socket.asObservable() } },
      ],
    });
  });

  function signedInStore(role = 'MEMBER') {
    auth.signIn({ id: 'u1', team: { id: 't1', name: 'Red Fox' } }, role);
    const store = TestBed.inject(LabTrackersStore);
    TestBed.tick();
    return store;
  }

  it("loads the copies of every team the user is on once signed in", () => {
    const store = signedInStore();
    expect(trackerService.getMyLabTrackers).toHaveBeenCalled();
    expect(store.teamLabs().map(t => t.id)).toEqual(['a', 'b']);
    expect(store.runningCount()).toBe(1);
  });

  it('applies socket updates for its team and, for staff, ignores other teams', () => {
    const store = signedInStore('FACILITATOR');
    socket.next({ type: 'labTracker', action: 'updated', labTracker: { id: 'b', labStatus: 'ACTIVE', labOwner: { id: 't1' } } });
    socket.next({ type: 'labTracker', action: 'updated', labTracker: { id: 'x', labStatus: 'ACTIVE', labOwner: { id: 't2' } } });
    socket.next({ type: 'labTracker', action: 'updated', labTracker: { id: 'y', labStatus: 'ACTIVE', labOwner: { id: 'lab-team' } } });
    socket.next({ type: 'heartbeat' });

    expect(store.byId().get('b')?.labStatus).toBe(LabStatus.ACTIVE);
    expect(store.byId().has('x')).toBeFalse();
    expect(store.byId().has('y')).toBeTrue();
    expect(store.runningCount()).toBe(3);
  });

  it("adds a player's own and lab team copies that start after the page loaded, but not shared ones", () => {
    const store = signedInStore();
    socket.next({ type: 'labTracker', action: 'updated', labTracker: { id: 'p', labStatus: 'STARTING', ownerUserId: 'u1' } });
    socket.next({ type: 'labTracker', action: 'updated', labTracker: { id: 'lt', labStatus: 'ACTIVE', labOwner: { id: 'lab-team-9' } } });
    socket.next({ type: 'labTracker', action: 'updated', labTracker: { id: 's', labStatus: 'ACTIVE', roomId: 'r1' } });
    expect(store.byId().has('p')).toBeTrue();
    expect(store.byId().has('lt')).toBeTrue();
    expect(store.byId().has('s')).toBeFalse();
  });

  it("keeps staff to their own player copy, not other players'", () => {
    const store = signedInStore('ADMIN');
    socket.next({ type: 'labTracker', action: 'updated', labTracker: { id: 'p', labStatus: 'ACTIVE', ownerUserId: 'u1' } });
    socket.next({ type: 'labTracker', action: 'updated', labTracker: { id: 'q', labStatus: 'ACTIVE', ownerUserId: 'u2' } });
    expect(store.byId().has('p')).toBeTrue();
    expect(store.byId().has('q')).toBeFalse();
  });

  it('drops removed and deleted trackers', () => {
    const store = signedInStore();
    socket.next({ type: 'labTracker', action: 'removed', labTracker: { id: 'a', labOwner: { id: 't1' } } });
    socket.next({ type: 'labTracker', action: 'updated', labTracker: { id: 'b', labStatus: 'DELETED', labOwner: { id: 't1' } } });
    expect(store.teamLabs()).toEqual([]);
  });

  it('shows a request in flight on that lab only', () => {
    const store = signedInStore();
    const [a, b] = store.teamLabs();
    store.setPending('a', 'PAUSING');
    expect(store.displayState()(a)).toBe('PAUSING');
    expect(store.displayState()(b)).toBe(LabStatus.PAUSED);
    store.clearPending('a');
    expect(store.displayState()(a)).toBe(LabStatus.ACTIVE);
  });

  it('empties when the user signs out', () => {
    const store = signedInStore();
    auth.signOutNow();
    TestBed.tick();
    expect(store.trackers()).toEqual([]);
  });

  it('keeps a shared copy the list returns, and reads the list again when that lab changes but not on answers there', () => {
    jasmine.clock().install();
    try {
      const shared = new LabTracker({ id: 's1', labStatus: LabStatus.ACTIVE, roomId: 'r1', labStarted: { name: 'Pivot' } });
      trackerService.getMyLabTrackers.and.returnValue(of([tracker('a', LabStatus.ACTIVE), shared]));
      const store = signedInStore();
      expect(store.teamLabs().map(t => t.id)).toEqual(['a', 's1']);
      trackerService.getMyLabTrackers.calls.reset();

      socket.next({ type: 'roomActivity', roomId: 'r1', userId: 'u2' });
      socket.next({ type: 'roomActivity', roomId: 'r9' });
      expect(trackerService.getMyLabTrackers).not.toHaveBeenCalled();

      trackerService.getMyLabTrackers.and.returnValue(of([tracker('a', LabStatus.ACTIVE), { ...shared, labStatus: LabStatus.PAUSED } as LabTracker]));
      socket.next({ type: 'roomActivity', roomId: 'r1' });
      expect(trackerService.getMyLabTrackers).toHaveBeenCalledTimes(1);
      expect(store.byId().get('s1')?.labStatus).toBe(LabStatus.PAUSED);
      socket.next({ type: 'roomActivity', roomId: 'r1' });
      socket.next({ type: 'roomActivity', roomId: 'r1' });
      expect(trackerService.getMyLabTrackers).toHaveBeenCalledTimes(1);
      jasmine.clock().tick(10_000);
      expect(trackerService.getMyLabTrackers).toHaveBeenCalledTimes(2);
    } finally {
      jasmine.clock().uninstall();
    }
  });
});
