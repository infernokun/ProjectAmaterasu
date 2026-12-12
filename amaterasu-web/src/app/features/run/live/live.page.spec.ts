import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { Subject, of } from 'rxjs';
import { RoomsStore } from '../../../core/stores/rooms.store';
import { AuthService } from '../../../services/auth.service';
import { RoomService } from '../../../services/ctf/room.service';
import { WebsocketService } from '../../../services/websocket.service';
import { FakeAuthService } from '../../../testing/fake-auth';
import { PlayApiService } from '../../play/data/play-api.service';
import { RoomLive } from '../../play/data/play.models';
import { LabManageApi } from '../../play/labs/manage/lab-manage-api.service';
import { LabControls } from '../../play/labs/manage/lab-manage.models';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { LivePage } from './live.page';

const live = (roomId: string, roomName: string): RoomLive => ({
  roomId, roomName, playerCount: 0, teamCount: 0, solvesRecent: 0, solvesTotal: 0, wrongRecent: 0, topWrong: null,
  hintsUnlocked: 0, hintPoints: 0, feed: [], challenges: [], players: [],
});

const controls: LabControls = {
  rules: { opensAt: null, closesAt: null, freezeAt: null, answersPerMinute: 10 }, answersClosed: true, labState: 'PAUSED', pauseStopsAnswers: true,
};

describe('LivePage room picker', () => {
  let api: jasmine.SpyObj<PlayApiService>;
  let rooms: jasmine.SpyObj<RoomService>;
  let socket: Subject<unknown>;
  let toast: jasmine.SpyObj<ToastService>;
  let fixture: ComponentFixture<LivePage> | undefined;
  const auth = new FakeAuthService();

  afterEach(() => {
    fixture?.destroy();
    fixture = undefined;
  });

  function create(facilitated: { id: string; name: string }[], currentRoom?: { id: string }) {
    api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['live', 'allTrackers', 'teams', 'labEnvironment', 'environmentAction',
      'pauseLab']);
    api.labEnvironment.and.returnValue(of(null));
    api.live.and.callFake((id: string) => of(live(id, facilitated.find(room => room.id === id)?.name ?? id)));
    api.allTrackers.and.returnValue(of([]));
    api.teams.and.returnValue(of([]));
    socket = new Subject();
    rooms = jasmine.createSpyObj<RoomService>('RoomService', ['getFacilitatedRooms']);
    rooms.getFacilitatedRooms.and.returnValue(of({ code: 200, message: '', data: facilitated } as any));
    toast = jasmine.createSpyObj<ToastService>('ToastService', ['success', 'show', 'info', 'error']);
    TestBed.configureTestingModule({
      imports: [LivePage],
      providers: [
        provideRouter([]),
        { provide: AuthService, useValue: auth },
        { provide: PlayApiService, useValue: api },
        { provide: RoomService, useValue: rooms },
        { provide: RoomsStore, useValue: { load: () => undefined, currentRoom: () => currentRoom, rooms: () => [] } },
        { provide: WebsocketService, useValue: { getMessage: () => socket.asObservable() } },
        { provide: LabManageApi, useValue: { controls: () => of(controls) } },
        // A real toast keeps whenStable() waiting on its dismiss timer for seconds
        { provide: ToastService, useValue: toast },
      ],
    });
    fixture = TestBed.createComponent(LivePage);
    return fixture;
  }

  async function settle(fixture: ReturnType<typeof create>) {
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
  }

  it('only lists the rooms the facilitator runs', async () => {
    auth.signIn({ id: 'f1', username: 'dkim' }, 'FACILITATOR');
    const fixture = create([{ id: 'r1', name: 'Winter Range' }, { id: 'r2', name: 'Spring Cup' }]);
    await settle(fixture);
    const options = [...(fixture.nativeElement as HTMLElement).querySelectorAll('#room-pick option')].map(o => o.textContent!.trim());
    expect(options).toEqual(['Winter Range', 'Spring Cup']);
    expect(api.live).toHaveBeenCalledWith('r1');
  });

  it('skips a current room the facilitator does not run', async () => {
    auth.signIn({ id: 'f1', username: 'dkim' }, 'FACILITATOR');
    const fixture = create([{ id: 'r2', name: 'Spring Cup' }], { id: 'r1' });
    await settle(fixture);
    expect(api.live).toHaveBeenCalledWith('r2');
    expect(api.live).not.toHaveBeenCalledWith('r1');
  });

  it('tells a facilitator with no rooms how to get one', async () => {
    auth.signIn({ id: 'f1', username: 'dkim' }, 'FACILITATOR');
    const fixture = create([]);
    await settle(fixture);
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('Ask a lab\'s author to add you as a facilitator');
    expect(api.live).not.toHaveBeenCalled();
  });

  it('shows whether the lab takes answers, and the freeze control', async () => {
    auth.signIn({ id: 'f1', username: 'dkim' }, 'FACILITATOR');
    const fixture = create([{ id: 'r1', name: 'Winter Range' }]);
    await settle(fixture);
    await fixture.whenStable();
    fixture.detectChanges();
    const bar = (fixture.nativeElement as HTMLElement).querySelector('app-manage-controls')!;
    expect(bar.textContent).toContain('Closed while paused');
    expect(bar.textContent).toContain('Freeze now');
  });

  it('lists the lab\'s copies and rebuilds one after the confirm step', async () => {
    auth.signIn({ id: 'f1', username: 'dkim' }, 'FACILITATOR');
    const fixture = create([{ id: 'r1', name: 'Winter Range' }]);
    const copies = [
      { target: 'team:red', label: 'Red', teamId: 'red', solo: false, members: 2, status: 'RUNNING' as const, trackerId: 't1', tracker: null,
        server: 'pve-a', serverOnline: true },
      { target: 'solo', label: 'Solo copy', teamId: null, solo: true, members: 1, status: 'NOT_RUNNING' as const, trackerId: null, tracker: null },
    ];
    api.labEnvironment.and.returnValue(of({ copies } as never));
    const confirm = TestBed.inject(ConfirmService);
    spyOn(confirm, 'open').and.returnValue(of('confirm'));
    api.environmentAction.and.returnValue(of({ successful: true, message: 'Copy rebuilt', environment: null }));
    await settle(fixture);
    const el = fixture.nativeElement as HTMLElement;
    const rows = [...el.querySelectorAll('.copy-row')];
    expect(rows.map(row => row.querySelector('strong')!.textContent)).toEqual(['Red', 'Solo copy']);
    expect(rows[1].querySelector('button')).toBeNull();
    (rows[0].querySelector('button') as HTMLButtonElement).click();
    await fixture.whenStable();
    expect(confirm.open).toHaveBeenCalledWith(jasmine.objectContaining({ title: 'Rebuild Red?' }));
    expect(api.environmentAction).toHaveBeenCalledWith('r1', 'rebuild', 'team:red');
    expect(toast.success).toHaveBeenCalledWith('Red: Copy rebuilt');
  });

  it('shows the lab run controls with the copies, and pauses the lab', async () => {
    auth.signIn({ id: 'f1', username: 'dkim' }, 'FACILITATOR');
    const fixture = create([{ id: 'r1', name: 'Winter Range' }]);
    api.labEnvironment.and.returnValue(of({
      labId: 'def1', labName: 'Hunt', labType: 'VIRTUAL_MACHINE', mode: 'PER_PLAYER', status: 'NOT_RUNNING', trackerId: null, tracker: null,
      canControl: true, note: null, copiesRunning: 0, copies: [], ownedCopies: true, labState: 'RUNNING', labStartedAt: '2026-12-09T09:00:00Z',
      labRun: { state: 'RUNNING', changedAt: '2026-12-09T09:00:00Z', changedBy: 'dkim', autoRun: false, opensAt: null, closesAt: null,
        pauseStopsAnswers: true, session: null },
    }));
    api.pauseLab.and.returnValue(of({ successful: true, message: 'Lab paused', environment: null }));
    await settle(fixture);
    const el = fixture.nativeElement as HTMLElement;
    expect(el.querySelector('app-lab-run .state')!.textContent).toContain('Running');
    [...el.querySelectorAll<HTMLButtonElement>('app-lab-run button')].find(b => b.textContent!.trim() === 'Pause lab')!.click();
    await fixture.whenStable();
    expect(api.pauseLab).toHaveBeenCalledWith('r1');
    expect(toast.success).toHaveBeenCalledWith('Lab paused');
  });

  it("re-reads the copies on this lab's changes through a burst, and ignores other labs", async () => {
    auth.signIn({ id: 'f1', username: 'dkim' }, 'FACILITATOR');
    const fixture = create([{ id: 'r1', name: 'Winter Range' }]);
    api.labEnvironment.and.returnValue(of({ labId: 'def1', copies: [{ target: 'team:red', label: 'Red', status: 'RUNNING', trackerId: 't1', tracker: null }] } as never));
    await settle(fixture);
    api.labEnvironment.calls.reset();
    jasmine.clock().install();
    try {
      const tracker = (id: string, labId: string) => ({ type: 'labTracker', action: 'updated', labTracker: { id, labStarted: { id: labId } } });
      socket.next(tracker('x9', 'other'));
      expect(api.labEnvironment).not.toHaveBeenCalled();
      for (let i = 0; i < 20; i++) {
        socket.next(tracker('t1', 'def1'));
        jasmine.clock().tick(200);
      }
      // Leading, then about once a second, rather than waiting for a quiet moment
      expect(api.labEnvironment.calls.count()).toBeGreaterThanOrEqual(4);
      expect(api.labEnvironment.calls.count()).toBeLessThanOrEqual(6);
      api.labEnvironment.calls.reset();
      jasmine.clock().tick(2000);
      socket.next({ type: 'roomActivity', roomId: 'r1' });
      expect(api.labEnvironment).toHaveBeenCalledWith('r1');
      socket.next({ type: 'roomActivity', roomId: 'r2' });
      jasmine.clock().tick(2000);
      expect(api.labEnvironment.calls.count()).toBe(1);
      socket.next({ type: 'resync' });
      expect(api.labEnvironment.calls.count()).toBe(2);
    } finally {
      jasmine.clock().uninstall();
    }
  });
});
