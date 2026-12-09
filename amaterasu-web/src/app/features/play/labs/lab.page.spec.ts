import { Component, signal } from '@angular/core';
import { HttpErrorResponse } from '@angular/common/http';
import { MatDialog } from '@angular/material/dialog';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { Router, provideRouter, withComponentInputBinding, withRouterConfig } from '@angular/router';
import { RouterTestingHarness } from '@angular/router/testing';
import { Observable, Subject, of, throwError } from 'rxjs';
import { CrumbsService } from '../../../core/crumbs.service';
import { AnnouncementsService } from '../../../core/services/announcements.service';
import { Announcement } from '../../../models/announcement.model';
import { KEEP_SCROLL } from '../../../core/page';
import { RoomsStore } from '../../../core/stores/rooms.store';
import { AuthService } from '../../../services/auth.service';
import { WebsocketService } from '../../../services/websocket.service';
import { FakeAuthService } from '../../../testing/fake-auth';
import { PlayApiService } from '../data/play-api.service';
import { ChallengeView, EnvironmentActionResult, EnvironmentView, RoomOverview } from '../data/play.models';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { RoomPlayStore } from '../rooms/room-play.store';
import { LabPage } from './lab.page';
import { LAB_SPLIT } from './lab-workspace';

/** Stands in for Details, Console and the other sub-pages. */
@Component({ selector: 'app-sub-stub', template: '<p class="sub-stub">Sub-page</p>' })
class SubStub {}

const question = (id: string, title: string): ChallengeView => ({ id, title, category: 'Web', difficulty: null, points: 100, author: null,
  maxAttempts: null, solves: 0, state: 'OPEN', releaseDate: null, expirationDate: null, description: 'Look', attachments: [], hints: [],
  attempts: 0, solved: false, solvedAt: null, solvedByTeammates: [] });

let posted: Announcement[] = [];
const announcements = { list: jasmine.createSpy('list').and.callFake(() => of(posted)) };

describe('LabPage', () => {
  let fixture: ComponentFixture<LabPage>;
  let overview: RoomOverview;
  let api: jasmine.SpyObj<PlayApiService>;
  let socket: Subject<unknown>;

  beforeEach(() => {
    posted = [];
    announcements.list.calls.reset();
  });

  afterEach(() => {
    try {
      TestBed.inject(MatDialog).closeAll();
    } catch {
      // No test bed this time
    }
    document.querySelectorAll('.cdk-overlay-container').forEach(node => node.remove());
  });
  const popup = () => document.querySelector('app-challenge-dialog');

  async function render(patch: Partial<RoomOverview> = {},
                        arrive: Observable<EnvironmentActionResult> = of({ successful: true, message: 'Not running', environment: null })) {
    overview = {
      room: { id: 'r1', name: 'On Call', surroundTag: null, creator: null, facilitators: [], scenario: '## Situation\nThe shop is down.',
        environmentMode: 'PER_TEAM', canRun: false, teamCredit: 'SEE_TEAMMATES' },
      playerCount: 2, teamCount: 1, me: { points: 0, rank: 0, solved: 0, teamId: 'red', teamName: 'Red' },
      challenges: [question('q1', 'Find the log')],
      environment: { labId: 'def1', labName: 'Shop', labType: 'DOCKER_COMPOSE', mode: 'PER_TEAM', status: 'NOT_RUNNING', trackerId: null,
        tracker: null, copyLabel: "Red's copy", canControl: false, note: null, labState: 'STOPPED',
        copiesRunning: 0, copies: [] },
      files: [],
      ...patch,
    };
    api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['overview', 'standings', 'tracker', 'solves', 'arrive']);
    api.overview.and.returnValue(of(overview));
    api.arrive.and.returnValue(arrive);
    socket = new Subject();
    api.solves.and.returnValue(of([]));
    api.standings.and.returnValue(of({ roomId: 'r1', roomName: 'On Call', players: [], teams: [] }));
    const auth = new FakeAuthService();
    auth.signIn({ id: 'u1' }, 'MEMBER');
    TestBed.configureTestingModule({
      imports: [LabPage],
      providers: [
        provideRouter([]),
        { provide: PlayApiService, useValue: api },
        { provide: AuthService, useValue: auth },
        { provide: WebsocketService, useValue: { getMessage: () => socket.asObservable() } },
        { provide: AnnouncementsService, useValue: announcements },
        { provide: RoomsStore, useValue: { setCurrentRoom: jasmine.createSpy('setCurrentRoom') } },
        { provide: LAB_SPLIT, useValue: signal(false) },
      ],
    });
    fixture = TestBed.createComponent(LabPage);
    fixture.componentRef.setInput('labId', 'r1');
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const buttons = () => [...el().querySelectorAll('button')].map(b => b.textContent!.trim());

  const showChallenges = async () => {
    [...el().querySelectorAll<HTMLButtonElement>('.sections .tab')].find(b => b.textContent!.includes('Challenges'))!.click();
    fixture.detectChanges();
    await fixture.whenStable();
  };

  describe('arriving in a running lab', () => {
    const env = (patch: Partial<EnvironmentView> = {}): EnvironmentView => ({
      labId: 'def1', labName: 'Shop', labType: 'DOCKER_COMPOSE', mode: 'PER_PLAYER', status: 'NOT_RUNNING', trackerId: null, tracker: null,
      copyLabel: "Red's copy", canControl: false, note: null, copiesRunning: 0, copies: [], ownedCopies: true,
      labState: 'RUNNING', labStartedAt: '2026-12-09T09:00:00Z', labRun: null, ...patch,
    });
    const store = () => fixture.debugElement.injector.get(RoomPlayStore);
    const set = async (patch: Partial<EnvironmentView>) => {
      store().setEnvironment(env(patch));
      fixture.detectChanges();
      await fixture.whenStable();
    };

    it('arrives once when the page opens on a running lab, and uses the answer', async () => {
      const starting = env({ trackerId: 'p1', tracker: { id: 'p1', pendingAction: 'STARTING' }, status: 'STARTING' });
      await render({ environment: env() }, of({ successful: true, message: 'Your copy is starting', environment: starting }));
      expect(api.arrive).toHaveBeenCalledOnceWith('r1');
      expect(store().overview()!.environment!.trackerId).toBe('p1');
      await set({ trackerId: 'p1', status: 'RUNNING', copiesRunning: 2 });
      await set({ trackerId: 'p1', status: 'RUNNING', copiesRunning: 3 });
      expect(api.arrive).toHaveBeenCalledTimes(1);
    });

    it('arrives again once for a new start of the lab', async () => {
      await render({ environment: env({ labState: 'STOPPED', labStartedAt: null }) });
      expect(api.arrive).not.toHaveBeenCalled();
      await set({ labState: 'RUNNING', labStartedAt: '2026-12-09T10:00:00Z' });
      await set({ labState: 'RUNNING', labStartedAt: '2026-12-09T10:00:00Z' });
      expect(api.arrive).toHaveBeenCalledTimes(1);
      await set({ labState: 'PAUSED', labStartedAt: '2026-12-09T10:00:00Z' });
      await set({ labState: 'RUNNING', labStartedAt: '2026-12-09T11:00:00Z' });
      expect(api.arrive).toHaveBeenCalledTimes(2);
    });

    it('arrives again once when their copy goes away while the lab runs', async () => {
      await render({ environment: env({ trackerId: 'p1', status: 'RUNNING' }) });
      expect(api.arrive).toHaveBeenCalledTimes(1);
      await set({ trackerId: null, status: 'NOT_RUNNING' });
      await set({ trackerId: null, status: 'NOT_RUNNING', copiesRunning: 1 });
      expect(api.arrive).toHaveBeenCalledTimes(2);
      await set({ trackerId: 't7', status: 'NOT_RUNNING' });
      expect(api.arrive).toHaveBeenCalledTimes(3);
      await set({ trackerId: 't7', status: 'NOT_RUNNING' });
      expect(api.arrive).toHaveBeenCalledTimes(3);
    });

    it('does not loop when the answer is still no copy, or arrive is refused', async () => {
      await render({ environment: env() },
        throwError(() => new HttpErrorResponse({ status: 403, error: { data: { environment: env({ note: 'Removed' }) } } })));
      fixture.detectChanges();
      await fixture.whenStable();
      expect(api.arrive).toHaveBeenCalledTimes(1);
      expect(store().overview()!.environment!.note).toBe('Removed');
    });

    it('never arrives for those who run the lab', async () => {
      await render({ environment: env({ canControl: true }) });
      await set({ canControl: true, labStartedAt: '2026-12-09T12:00:00Z' });
      expect(api.arrive).not.toHaveBeenCalled();
    });

    it("bumps the access version when the viewer's copy changes on the server, not another one", async () => {
      await render({ environment: env({ trackerId: 'p1', status: 'RUNNING' }) });
      const before = store().accessVersion();
      socket.next({ type: 'labTracker', action: 'updated', labTracker: { id: 'other', labStatus: 'ACTIVE' } });
      expect(store().accessVersion()).toBe(before);
      socket.next({ type: 'labTracker', action: 'updated', labTracker: { id: 'p1', labStatus: 'ACTIVE' } });
      expect(store().accessVersion()).toBe(before + 1);
    });
  });

  it('opens without joining: no Join, no team picker, and a question opens with its answer box', async () => {
    await render();
    expect(el().textContent).toContain('On Call');
    expect(buttons().some(label => /join/i.test(label))).toBeFalse();
    expect(el().textContent).not.toContain('Join or create a team');
    expect(el().textContent).not.toContain('You play solo');
    fixture.componentRef.setInput('challenge', 'q1');
    fixture.detectChanges();
    await fixture.whenStable();
    expect(popup()!.querySelector('#ch-title')!.textContent).toContain('Find the log');
    expect(popup()!.querySelector('input#flag-in')).not.toBeNull();
  });

  it("shows the lab's announcements above everything, with no delete for players", async () => {
    posted = [{ id: 'a1', roomId: 'r1', roomName: 'On Call', message: 'Break at **noon**', severity: 'INFO', authorUsername: 'sbell',
      createdAt: new Date().toISOString() }];
    await render();
    await new Promise(resolve => setTimeout(resolve));
    fixture.detectChanges();
    expect(announcements.list).toHaveBeenCalledWith('r1');
    const strip = el().querySelector('app-announcements-strip')!;
    expect(strip.textContent).toContain('Break at noon');
    expect(strip.compareDocumentPosition(el().querySelector('.lab-head')!) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    expect(strip.querySelector('[aria-label="Delete this announcement for everyone"]')).toBeNull();
  });

  it('starts a player who has not scored on the scenario, and everyone else on the board', async () => {
    await render();
    expect(el().querySelector('app-scenario-card')).not.toBeNull();
    expect(el().querySelector('.board')).toBeNull();
    TestBed.resetTestingModule();
    await render({ me: { points: 100, rank: 1, solved: 1, teamId: 'red', teamName: 'Red' } });
    expect(el().querySelector('.board')).not.toBeNull();
    expect(el().querySelector('app-scenario-card')).toBeNull();
  });

  it('shows a player no admin scenario, not even an empty section or the switch', async () => {
    await render();
    expect(el().querySelector('.admin-scenario')).toBeNull();
    expect(el().querySelector('.scenario-pick')).toBeNull();
    expect(el().textContent).not.toContain('Admin scenario');
  });

  it('lets staff switch between the player and admin scenario in the same place, marked staff only', async () => {
    await render({ room: { id: 'r1', name: 'On Call', surroundTag: null, creator: null, facilitators: [], scenario: 'The shop is down.',
      environmentMode: 'PER_TEAM', canRun: true, teamCredit: 'SEE_TEAMMATES', adminScenario: '## pgAdmin\nTunnel to {{address}}, then admin / hunter2.' } });
    expect(el().querySelector('app-scenario-card')).not.toBeNull();
    expect(el().querySelector('.admin-scenario')).toBeNull();
    [...el().querySelectorAll<HTMLButtonElement>('.scenario-pick button')].find(b => b.textContent!.includes('Admin scenario'))!.click();
    fixture.detectChanges();
    const notes = el().querySelector('.admin-scenario')!;
    expect(el().querySelector('app-scenario-card')).toBeNull();
    expect(notes.querySelector('h2')!.textContent).toContain('Admin scenario');
    expect(notes.textContent).toContain('Staff only');
    expect(notes.textContent).toContain('admin / hunter2');
    expect(notes.querySelector('app-lab-markdown .ph-wait')!.textContent).toContain('available once the environment is running');
  });

  it('puts the environment above the scenario and shows the team quietly in the header', async () => {
    await render();
    const env = el().querySelector('app-environment-bar')!;
    const scenario = el().querySelector('app-scenario-card')!;
    expect(env.compareDocumentPosition(scenario) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    expect(el().querySelector('.page-head')!.textContent).toContain('Team Red');
    expect(el().textContent).toContain('Waiting for your instructor to start this lab.');
    expect(buttons()).not.toContain('Start');
  });

  it('shows no team tag for a player without a team', async () => {
    await render({ me: { points: 0, rank: 0, solved: 0, teamId: null, teamName: null } });
    expect(el().querySelector('.page-head')!.textContent).not.toContain('Team ');
  });

  describe('the board', () => {
    const tiles = () => [...el().querySelectorAll<HTMLButtonElement>('.tile')];

    it('groups questions under their category, with the rest of the name on the tile, and marks solved ones', async () => {
      await render({ challenges: [
        { ...question('q1', 'Cheapest GPU'), category: 'Postgres: joins', difficulty: 'EASY', solved: true },
        { ...question('q2', 'Stored secret'), category: 'MySQL: catalog' },
        { ...question('q3', 'Opens later'), category: 'MySQL: catalog', state: 'LOCKED' },
      ] });
      await showChallenges();
      expect([...el().querySelectorAll('.group-head h2')].map(h => h.textContent!.trim())).toEqual(['Postgres', 'MySQL']);
      expect(tiles()[0].querySelector('.tile-sub')!.textContent).toContain('joins');
      expect(tiles()[0].querySelectorAll('.dots i').length).toBe(2);
      expect(tiles()[0].classList).toContain('solved');
      expect(tiles()[0].getAttribute('aria-label')).toBe('Cheapest GPU, 100 points, solved');
      expect(tiles()[2].classList).toContain('locked');
      expect(el().querySelector('.group-head')!.textContent).toContain('1 of 1 solved');
    });

    it('puts a picked question in the address, which opens its popup, and never opens a locked one', async () => {
      await render({ challenges: [question('q1', 'Find the log'), { ...question('q2', 'Later'), state: 'LOCKED' }] });
      await showChallenges();
      const navigate = spyOn(TestBed.inject(Router), 'navigate').and.resolveTo(true);
      tiles()[0].click();
      expect(navigate).toHaveBeenCalledOnceWith([], { queryParams: { challenge: 'q1' }, queryParamsHandling: 'merge', info: KEEP_SCROLL });
      tiles()[1].click();
      expect(navigate).toHaveBeenCalledTimes(1);
    });

    it('filters by search and by solved', async () => {
      await render({ challenges: [{ ...question('q1', 'Find the log'), solved: true }, question('q2', 'Read the dump')] });
      await showChallenges();
      const search = el().querySelector<HTMLInputElement>('.board-search input')!;
      search.value = 'dump';
      search.dispatchEvent(new Event('input'));
      fixture.detectChanges();
      expect(tiles().map(t => t.querySelector('.tile-title')!.textContent)).toEqual(['Read the dump']);
      search.value = '';
      search.dispatchEvent(new Event('input'));
      [...el().querySelectorAll<HTMLButtonElement>('.seg button')].find(b => b.textContent!.trim() === 'Solved')!.click();
      fixture.detectChanges();
      expect(tiles().map(t => t.querySelector('.tile-title')!.textContent)).toEqual(['Find the log']);
    });

    it('shows a question held back by another as "After" it, and opens it to say what to solve first', async () => {
      await render({ challenges: [question('q1', 'Find the log'),
        { ...question('q2', 'Read the dump'), state: 'LOCKED', description: null, requires: [{ id: 'q1', title: 'Find the log' }] }] });
      await showChallenges();
      expect(tiles()[1].classList).toContain('locked');
      expect(tiles()[1].querySelector('.tile-note')!.textContent).toBe('After Find the log');
      expect(tiles()[1].getAttribute('aria-label')).toBe('Read the dump, 100 points, After Find the log');
      fixture.componentRef.setInput('challenge', 'q2');
      fixture.detectChanges();
      await fixture.whenStable();
      expect(popup()!.textContent).toContain('Solve Find the log first');
      expect(popup()!.querySelector('input#flag-in')).toBeNull();
    });
  });

  describe('lab rules', () => {
    const room = (patch: Partial<RoomOverview['room']>): RoomOverview['room'] => ({ id: 'r1', name: 'On Call', surroundTag: null,
      creator: null, facilitators: [], scenario: null, environmentMode: 'NONE', canRun: false, teamCredit: 'SEE_TEAMMATES', ...patch });

    it('shows a countdown to the close in the header', async () => {
      const closesAt = new Date(Date.now() + (2 * 60 + 14) * 60_000 - 1000).toISOString();
      await render({ room: room({ phase: 'OPEN', closesAt, serverTime: new Date().toISOString() }) });
      expect(el().querySelector('app-lab-clock')!.textContent).toContain('2 h 14 m left');
    });

    it('says when a lab opens instead of listing questions, and when it closed', async () => {
      const opensAt = new Date(Date.now() + 35 * 60_000).toISOString();
      await render({ room: room({ phase: 'UPCOMING', opensAt }), challenges: [] });
      await showChallenges();
      expect(el().querySelector('app-lab-clock')!.textContent).toContain('Opens in 35 m');
      expect(el().textContent).toContain('The questions show here when the lab opens.');
      TestBed.resetTestingModule();
      await render({ room: room({ phase: 'CLOSED', closesAt: new Date(Date.now() - 60_000).toISOString() }) });
      expect(el().querySelector('app-lab-clock')!.textContent).toContain('Closed');
      expect(el().textContent).toContain('Answers are no longer accepted.');
    });

    it('shows paused submissions on the board and keeps the answer box closed', async () => {
      await render({ room: room({ phase: 'OPEN', submissionsPaused: true }) });
      expect(el().querySelector('.banner.warn')!.textContent).toContain('Submissions are paused.');
      fixture.componentRef.setInput('challenge', 'q1');
      fixture.detectChanges();
      await fixture.whenStable();
      expect(popup()!.querySelector('input#flag-in')).toBeNull();
      expect(popup()!.textContent).toContain('Submissions are paused');
    });

    it('notes a frozen scoreboard in the header', async () => {
      const freezeAt = new Date(Date.now() - 60_000).toISOString();
      await render({ room: room({ frozen: true, freezeAt }) });
      expect(el().querySelector('.lab-head')!.textContent).toContain('Scoreboard frozen at');
    });
  });

  it('forwards an old copy console address to the copy under its lab', async () => {
    const api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['overview', 'tracker']);
    api.overview.and.returnValue(throwError(() => new Error('404')));
    api.tracker.and.returnValue(of(new LabTracker({ id: 't1' })));
    const auth = new FakeAuthService();
    auth.signIn({ id: 'u1' }, 'MEMBER');
    TestBed.configureTestingModule({
      providers: [
        provideRouter([{ path: 'labs/:labId', component: LabPage, children: [{ path: 'console/:vmid', component: SubStub }] }],
          withComponentInputBinding(), withRouterConfig({ paramsInheritanceStrategy: 'always' })),
        { provide: PlayApiService, useValue: api },
        { provide: AuthService, useValue: auth },
        { provide: WebsocketService, useValue: { getMessage: () => new Subject().asObservable() } },
        { provide: AnnouncementsService, useValue: announcements },
        { provide: RoomsStore, useValue: { setCurrentRoom: jasmine.createSpy('setCurrentRoom') } },
        { provide: LAB_SPLIT, useValue: signal(false) },
      ],
    });
    const harness = await RouterTestingHarness.create();
    const navigate = spyOn(TestBed.inject(Router), 'navigate').and.resolveTo(true);
    await harness.navigateByUrl('/labs/t1/console/101');
    for (let i = 0; i < 3; i++) {
      await new Promise(resolve => setTimeout(resolve));
      harness.fixture.detectChanges();
    }
    expect(navigate).toHaveBeenCalledWith(['/environments', 't1', 'console', '101'], { replaceUrl: true });
  });

  describe('workspace', () => {
    let harness: RouterTestingHarness;
    const split = signal(true);

    async function open(url: string, wide: boolean, roles = 'MEMBER', patch: Partial<RoomOverview> = {}) {
      split.set(wide);
      const room = { id: 'r1', name: 'On Call', surroundTag: null, creator: null, facilitators: [], scenario: 'The shop is down.',
        environmentMode: 'PER_TEAM' as const, canRun: roles !== 'MEMBER', teamCredit: 'SEE_TEAMMATES' as const };
      const data: RoomOverview = {
        room, playerCount: 2, teamCount: 1, me: { points: 0, rank: 0, solved: 0, teamId: null, teamName: null },
        challenges: [question('q1', 'Find the log'), question('q2', 'Read the dump')],
        environment: { labId: 'def1', labName: 'Shop', labType: 'DOCKER_COMPOSE', mode: 'PER_TEAM', status: 'RUNNING', trackerId: 't1',
          tracker: null, canControl: false, note: null, copiesRunning: 1, copies: [] },
        files: [], ...patch,
      };
      const api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['overview', 'standings', 'tracker', 'solves']);
      api.overview.and.returnValue(of(data));
      api.solves.and.returnValue(of([]));
      api.standings.and.returnValue(of({ roomId: 'r1', roomName: 'On Call', players: [], teams: [] }));
      const auth = new FakeAuthService();
      auth.signIn({ id: 'u1' }, roles);
      TestBed.configureTestingModule({
        providers: [
          provideRouter([{
            path: 'labs/:labId', component: LabPage, children: [
              { path: 'details', component: SubStub, data: { title: 'Details' } },
              { path: 'console/:vmid', component: SubStub, data: { title: 'Console' } },
              { path: 'teams', component: SubStub, data: { title: 'Teams' } },
            ],
          }], withComponentInputBinding(), withRouterConfig({ paramsInheritanceStrategy: 'always' })),
          { provide: PlayApiService, useValue: api },
          { provide: AuthService, useValue: auth },
          { provide: WebsocketService, useValue: { getMessage: () => new Subject().asObservable() } },
          { provide: AnnouncementsService, useValue: announcements },
          { provide: RoomsStore, useValue: { setCurrentRoom: jasmine.createSpy('setCurrentRoom') } },
          { provide: LAB_SPLIT, useValue: split },
        ],
      });
      harness = await RouterTestingHarness.create();
      await go(url);
    }

    async function go(url: string) {
      await harness.navigateByUrl(url);
      await harness.fixture.whenStable();
      harness.fixture.detectChanges();
    }

    const page = () => harness.fixture.nativeElement as HTMLElement;
    /** The popup's close button, then its closing animation. */
    async function closePopup() {
      popup()!.querySelector<HTMLButtonElement>('button[aria-label="Close"]')!.click();
      for (let i = 0; i < 5 && popup(); i++) {
        await new Promise(resolve => setTimeout(resolve, 100));
        harness.fixture.detectChanges();
        await harness.fixture.whenStable();
      }
      harness.fixture.detectChanges();
      await harness.fixture.whenStable();
    }
    const tab = (label: string) => [...page().querySelectorAll<HTMLAnchorElement>('.views .tab')].find(a => a.textContent!.trim() === label);

    it('opens a linked question in a popup over the board, with nothing beside it', async () => {
      await open('/labs/r1?challenge=q2', true);
      expect(popup()!.querySelector('#ch-title')!.textContent).toContain('Read the dump');
      expect(page().querySelector('.side-pane')!.classList).toContain('idle');
      expect(tab('Questions')!.getAttribute('aria-current')).toBe('page');
    });

    it('opens a sub-page in the right pane, beside the questions, under a breadcrumb back to the lab', async () => {
      await open('/labs/r1/details', true);
      expect(page().querySelector('.lab-pane .sections')).not.toBeNull();
      expect(page().querySelector('.side-pane .sub-stub')).not.toBeNull();
      expect(page().querySelector('.side-pane app-challenge-detail')).toBeNull();
      expect(page().querySelector('#lab-pane-h')!.textContent).toContain('Details');
      expect(page().querySelector('.side-pane')!.getAttribute('aria-labelledby')).toBe('lab-pane-h');
      expect(tab('Details')!.getAttribute('aria-current')).toBe('page');
      expect(tab('Questions')!.getAttribute('aria-current')).toBeNull();
      expect(TestBed.inject(CrumbsService).custom()).toEqual([
        { label: 'Labs', link: '/labs' }, { label: 'On Call', link: ['/labs', 'r1'] }, { label: 'Details' },
      ]);
    });

    it('gives a sub-page the whole page with a Back to the lab on a narrow screen', async () => {
      await open('/labs/r1/details', false);
      expect(page().querySelector('.lab-pane')).toBeNull();
      expect(page().querySelector('.page-head')).toBeNull();
      expect(page().querySelector('.side-pane .sub-stub')).not.toBeNull();
      const back = page().querySelector<HTMLAnchorElement>('.pane-head a.back')!;
      expect(back.textContent).toContain('On Call');
      expect(back.getAttribute('aria-label')).toBe('Back to On Call');
      expect(back.getAttribute('href')).toBe('/labs/r1');
      expect([...page().querySelectorAll('button')].some(b => b.textContent!.includes('Pop out'))).toBeFalse();
    });

    it('does not reopen a closed question when the viewer comes back from a sub-page', async () => {
      await open('/labs/r1?challenge=q2', true, 'MEMBER', { me: { points: 100, rank: 1, solved: 1, teamId: null, teamName: null } });
      expect(popup()).not.toBeNull();
      await closePopup();
      expect(TestBed.inject(Router).url).toBe('/labs/r1');
      expect(popup()).toBeNull();
      expect(tab('Questions')!.getAttribute('href')).toBe('/labs/r1');
      await go('/labs/r1/details');
      expect(page().querySelector<HTMLAnchorElement>('.pane-head a.back')!.getAttribute('href')).toBe('/labs/r1');
      await go('/labs/r1');
      expect(popup()).toBeNull();
    });

    it('keeps a just-closed question shut when the lab reloads before the address catches up', async () => {
      await open('/labs/r1?challenge=q2', true, 'MEMBER', { me: { points: 100, rank: 1, solved: 1, teamId: null, teamName: null } });
      const navigate = spyOn(TestBed.inject(Router), 'navigate').and.resolveTo(true);
      await closePopup();
      expect(navigate).toHaveBeenCalledWith([], jasmine.objectContaining({ queryParams: { challenge: null }, replaceUrl: true }));
      // The address still says q2; a live update reloads the lab
      await harness.routeDebugElement!.injector.get(RoomPlayStore).reload();
      harness.fixture.detectChanges();
      await harness.fixture.whenStable();
      expect(popup()).toBeNull();
    });

    it('opens the popup on a narrow screen too', async () => {
      await open('/labs/r1?challenge=q1', false);
      expect(popup()!.querySelector('#ch-title')!.textContent).toContain('Find the log');
      expect(page().querySelector('.side-pane')!.classList).toContain('idle');
    });

    it('pops a sub-page out to the whole page and back', async () => {
      await open('/labs/r1/console/101', true);
      const popOut = [...page().querySelectorAll('button')].find(b => b.textContent!.includes('Pop out'))!;
      popOut.click();
      await harness.fixture.whenStable();
      harness.fixture.detectChanges();
      expect(TestBed.inject(Router).url).toBe('/labs/r1/console/101?full=1');
      expect(page().querySelector('.lab-pane')).toBeNull();
      expect(page().querySelector('.side-pane .sub-stub')).not.toBeNull();
      expect([...page().querySelectorAll('button')].some(b => b.textContent!.includes('Beside the questions'))).toBeTrue();
    });

    it('keeps the same sub-page when the screen narrows, so a console stays connected', async () => {
      await open('/labs/r1/console/101', true);
      const stub = page().querySelector('.sub-stub');
      split.set(false);
      harness.fixture.detectChanges();
      expect(page().querySelector('.lab-pane')).toBeNull();
      expect(page().querySelector('.sub-stub')).toBe(stub);
    });

    it('moves focus to the opened pane, and back to the lab on narrow screens', async () => {
      await open('/labs/r1', false);
      tab('Details')!.click();
      await harness.fixture.whenStable();
      harness.fixture.detectChanges();
      await harness.fixture.whenStable();
      expect(document.activeElement?.id).toBe('lab-pane-h');
      page().querySelector<HTMLAnchorElement>('.pane-head a.back')!.click();
      await harness.fixture.whenStable();
      harness.fixture.detectChanges();
      await harness.fixture.whenStable();
      expect(document.activeElement?.id).toBe('lab-h');
    });

    it('opens a question over a sub-page without leaving it', async () => {
      await open('/labs/r1/details', true, 'MEMBER', { me: { points: 100, rank: 1, solved: 1, teamId: null, teamName: null } });
      const navigate = spyOn(TestBed.inject(Router), 'navigate').and.resolveTo(true);
      [...page().querySelectorAll<HTMLButtonElement>('.tile')].find(b => b.textContent!.includes('Read the dump'))!.click();
      expect(navigate).toHaveBeenCalledOnceWith([], { queryParams: { challenge: 'q2' }, queryParamsHandling: 'merge', info: KEEP_SCROLL });
    });

    it('shows Teams and Manage only to those who run the lab', async () => {
      await open('/labs/r1', true, 'MEMBER');
      expect(tab('Teams')).toBeUndefined();
      expect(tab('Details')).toBeDefined();
      TestBed.resetTestingModule();
      await open('/labs/r1', true, 'FACILITATOR');
      expect(tab('Teams')).toBeDefined();
      expect(tab('Manage')).toBeDefined();
      expect(tab('Edit')).toBeUndefined();
    });
  });
});
