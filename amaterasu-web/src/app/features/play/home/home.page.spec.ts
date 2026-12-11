import { CUSTOM_ELEMENTS_SCHEMA, signal } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { of } from 'rxjs';
import { LabTrackersStore } from '../../../core/stores/lab-trackers.store';
import { RoomsStore } from '../../../core/stores/rooms.store';
import { LabStatus } from '../../../enums/lab-status.enum';
import { LabType } from '../../../enums/lab-type.enum';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { AuthService } from '../../../services/auth.service';
import { AnnouncementsStripComponent } from '../../../shared/ui/announcements-strip.component';
import { FakeAuthService } from '../../../testing/fake-auth';
import { PlayApiService } from '../data/play-api.service';
import { LabActionsService } from '../labs/lab-actions.service';
import { HomePage } from './home.page';
import { HomeStore } from './home.store';

describe('HomePage', () => {
  let fixture: ComponentFixture<HomePage>;

  const shared = new LabTracker({
    id: 'lt9', labStatus: LabStatus.ACTIVE, roomId: 'r1', remoteServer: { name: 'pve-a' },
    labStarted: { id: 'env1', name: 'Pivot range', labType: LabType.VIRTUAL_MACHINE },
    vms: [{ vmid: 101, name: 'target', status: 'running' }],
  });

  function render(trackers: LabTracker[]) {
    const auth = new FakeAuthService();
    auth.signIn({ id: 'u1', username: 'mkato' }, 'MEMBER');
    TestBed.configureTestingModule({
      imports: [HomePage],
      providers: [
        provideRouter([]),
        { provide: AuthService, useValue: auth },
        { provide: LabTrackersStore, useValue: {
          teamLabs: signal(trackers), loading: signal(false), error: signal(null), updatedAt: signal(null),
          runningCount: signal(trackers.length), displayState: signal((tracker: LabTracker) => tracker.labStatus), load: jasmine.createSpy('load'),
        } },
        { provide: RoomsStore, useValue: {
          currentRoom: signal(undefined), playedRooms: signal([]), byId: signal(new Map([['r1', { id: 'r1', name: 'Winter Range' }]])),
        } },
        { provide: LabActionsService, useValue: jasmine.createSpyObj('LabActionsService', ['pause', 'stop', 'resume', 'remove', 'restart']) },
        { provide: PlayApiService, useValue: { access: () => of({}) } },
      ],
    });
    TestBed.overrideComponent(HomePage, {
      remove: { imports: [AnnouncementsStripComponent], providers: [HomeStore] },
      add: { schemas: [CUSTOM_ELEMENTS_SCHEMA], providers: [{ provide: HomeStore, useValue: {
        failed: signal(false), me: signal(null), teammates: signal([]), overviews: signal({}), current: signal(null), activity: signal([]),
        loadRooms: () => undefined, loadStandings: () => undefined,
      } }] },
    });
    fixture = TestBed.createComponent(HomePage);
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;

  it('lists a shared copy the player joined under its lab, with its state and a way into the lab', () => {
    render([shared]);
    const card = el().querySelector<HTMLElement>('app-team-lab-card article')!;
    expect(card.getAttribute('aria-label')).toBe('Winter Range');
    expect(card.querySelector('.name')!.textContent).toContain('Winter Range');
    expect(card.textContent).toContain('Shared with everyone in the lab');
    expect(card.querySelector('app-status-badge')!.textContent).toContain('Active');
    expect(card.textContent).toContain('Connect with your own login.');
    const open = [...card.querySelectorAll<HTMLAnchorElement>('a.btn')].find(a => a.textContent!.includes('Open'))!;
    expect(open.getAttribute('href')).toBe('/labs/r1/details?copy=lt9');
    expect([...card.querySelectorAll('a.btn')].some(a => a.textContent!.includes('Console'))).toBeFalse();
  });

  it('links the console of a shared copy inside its lab when players may open it', () => {
    render([new LabTracker({ ...shared, labStarted: { ...shared.labStarted, sharedConsolesForPlayers: true } })]);
    const console = [...el().querySelectorAll<HTMLAnchorElement>('app-team-lab-card a.btn')].find(a => a.textContent!.includes('Console'))!;
    expect(console.getAttribute('href')).toBe('/labs/r1/console/101?copy=lt9');
  });
});
