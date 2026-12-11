import { ComponentFixture, TestBed } from '@angular/core/testing';
import { HttpErrorResponse } from '@angular/common/http';
import { MatDialog } from '@angular/material/dialog';
import { provideRouter } from '@angular/router';
import { Observable, Subject, of, throwError } from 'rxjs';
import { AnnouncementsService } from '../../../../core/services/announcements.service';
import { AuthService } from '../../../../services/auth.service';
import { WebsocketService } from '../../../../services/websocket.service';
import { ToastService } from '../../../../shared/services/toast.service';
import { FakeAuthService } from '../../../../testing/fake-auth';
import { AwardDialogComponent } from '../../../run/live/award-dialog.component';
import { LabStatus } from '../../../../enums/lab-status.enum';
import { PlayApiService } from '../../data/play-api.service';
import { EnvironmentActionResult, EnvironmentView } from '../../data/play.models';
import { LabManageApi } from './lab-manage-api.service';
import { LabTeamsView, ManageOverview, ManagePlayers, PlayerDetail, QuestionStats, Submission, SubmissionPage } from './lab-manage.models';
import { LabManagePage } from './lab-manage.page';
import { ManageActions } from './manage-actions.service';
import { ConfirmService } from '../../../../shared/services/confirm.service';
import {
  AcceptAnswerDialogComponent, CreditDialogComponent, GiveAttemptsDialogComponent, PlayerStatusDialogComponent, ResetDialogComponent,
  StartOverDialogComponent,
} from './manage-dialogs';

const overview: ManageOverview = {
  roomId: 'r1', roomName: 'Winter Range', teamMode: 'SITE', teamCredit: 'SHARED_SOLVES', environmentMode: 'NONE', players: 4,
  activePlayers: 3, teams: 1, questions: 2, solves: 2, attempts: 9, wrongAttempts: 7, nearMisses: 2, hintsUsed: 1, hintPoints: 10,
  firstActivityAt: '2026-11-12T09:00:00Z', bucketMinutes: 15,
  solvesOverTime: [{ at: '2026-11-12T09:00:00Z', solves: 1, attempts: 4 }, { at: '2026-11-12T09:15:00Z', solves: 1, attempts: 5 }],
  questionRates: [{ id: 'q1', title: 'Find the admin', points: 50, solves: 2, attemptedBy: 4, attempts: 9, solveRate: 50, hintsUsed: 1 }],
  copies: [],
};

const near: Submission = {
  id: 'a1:0', answerId: 'a1', index: 0, userId: 'u2', username: 'hwalsh', teamId: 't1', teamName: 'Night Owls', questionId: 'q1',
  questionTitle: 'Find the admin', questionPoints: 50, flag: 'admin', at: '2026-11-12T09:05:00Z', correct: false, creditedBy: null,
  questionSolved: false, nearMiss: { flagId: 'f1', flag: 'Admin', reasons: ['Wrong letter case'] },
};
const right: Submission = { ...near, id: 'a2:0', answerId: 'a2', userId: 'u3', username: 'dkim', teamId: null, teamName: null, flag: 'Admin',
  correct: true, questionSolved: true, nearMiss: null };
const page: SubmissionPage = { items: [near, right], page: 0, size: 50, total: 2, nearMisses: 1 };

const players: ManagePlayers = {
  players: [{ userId: 'u2', username: 'hwalsh', displayName: null, teamId: 't1', teamName: 'Night Owls', points: 40, solves: 0,
    attempts: 3, wrongAttempts: 3, hintsUsed: 1, hintPoints: 10, firstActivityAt: null, lastActivityAt: '2026-11-12T09:05:00Z' }],
  teams: [{ teamId: 't1', name: 'Night Owls', members: ['hwalsh'], points: 90, awardPoints: 50, solves: 0, attempts: 3, hintsUsed: 1 }],
};

const detail: PlayerDetail = {
  player: players.players[0],
  questions: [{ questionId: 'q1', title: 'Find the admin', points: 50, solved: false, solvedAt: null, score: 0, attempts: 3, hintsUsed: 1,
    hintPoints: 10, creditedBy: null, solvedByTeammate: null, attemptLimit: 3, extraAttempts: 0, lockedOut: true }],
  submissions: [near],
  history: [{ timestamp: '2026-11-12T09:01:00Z', totalPoints: 40, pointsChange: -10, reason: 'hint used', awardedBy: null, kind: null }],
  copy: { target: 'team:t1', label: "Night Owls's copy", status: 'RUNNING', deployed: true, server: 'pve-a', others: 1,
    otherNames: ['ana'] },
};

const questions: QuestionStats[] = [{ id: 'q1', title: 'Find the admin', category: 'Web', points: 50, attempts: 9, attemptedBy: 4, solves: 2,
  solveRate: 50, hintsUsed: 1, nearMisses: 2,
  wrongAnswers: [{ answer: 'admin', count: 3, players: 2, nearMiss: near.nearMiss }, { answer: 'root', count: 1, players: 1, nearMiss: null }] }];

describe('LabManagePage', () => {
  let environment: EnvironmentView | null = null;
  let fixture: ComponentFixture<LabManagePage>;
  let api: jasmine.SpyObj<LabManageApi>;
  let dialog: { open: jasmine.Spy };
  let socket: Subject<unknown>;
  let confirm: jasmine.SpyObj<ConfirmService>;
  let playApi: jasmine.SpyObj<PlayApiService>;
  const auth = new FakeAuthService();

  async function create(role = 'FACILITATOR',
                        teams: Observable<LabTeamsView> = of({ roomName: 'Winter Range', teamCredit: 'SHARED_SOLVES' } as LabTeamsView),
                        view: ManageOverview = overview, list: ManagePlayers = players) {
    auth.signIn({ id: 'f1', username: 'dkim' }, role);
    api = jasmine.createSpyObj<LabManageApi>('LabManageApi', ['teams', 'overview', 'submissions', 'players', 'player', 'questions',
      'activity']);
    api.teams.and.returnValue(teams);
    api.overview.and.returnValue(of(view));
    api.submissions.and.returnValue(of(page));
    api.players.and.returnValue(of(list));
    api.player.and.returnValue(of(detail));
    api.questions.and.returnValue(of(questions));
    api.activity.and.returnValue(of([
      { kind: 'SOLVE', at: '2026-11-12T09:10:00Z', who: 'dkim', team: null, text: 'solved Find the admin', detail: null, points: 50 },
      { kind: 'CREDIT', at: '2026-11-12T09:12:00Z', who: 'sbell', team: 'Night Owls', text: 'gave hwalsh credit', detail: 'Case slip', points: 50 },
      { kind: 'ENVIRONMENT', at: '2026-11-12T08:00:00Z', who: 'sbell', team: null, text: 'started Hunt', detail: null, points: null },
    ]));
    dialog = { open: jasmine.createSpy('open').and.returnValue({ afterClosed: () => of('Done') }) };
    socket = new Subject();
    confirm = jasmine.createSpyObj<ConfirmService>('ConfirmService', ['open']);
    playApi = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['extendCopy', 'environmentAction', 'labEnvironment', 'startLab']);
    playApi.labEnvironment.and.returnValue(of(environment));
    TestBed.configureTestingModule({
      imports: [LabManagePage],
      providers: [
        provideRouter([]),
        { provide: AuthService, useValue: auth },
        { provide: LabManageApi, useValue: api },
        { provide: MatDialog, useValue: dialog },
        { provide: ToastService, useValue: jasmine.createSpyObj<ToastService>('ToastService', ['success', 'error', 'info', 'show']) },
        { provide: WebsocketService, useValue: { getMessage: () => socket.asObservable() } },
        { provide: PlayApiService, useValue: playApi },
        { provide: ConfirmService, useValue: confirm },
        { provide: AnnouncementsService, useValue: { list: () => of([]), post: jasmine.createSpy('post') } },
      ],
    });
    fixture = TestBed.createComponent(LabManagePage);
    fixture.componentRef.setInput('labId', 'r1');
    await settle();
  }

  async function settle() {
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const button = (text: string, root: ParentNode = el()) => [...root.querySelectorAll('button')].find(b => b.textContent!.trim() === text)!;
  const tab = async (name: string) => {
    button(name).click();
    await settle();
  };

  it('opens on the overview with who is playing and the near misses', async () => {
    await create();
    expect(el().textContent).toContain('Winter Range');
    expect([...el().querySelectorAll('[role=tab]')].map(t => t.textContent!.trim()))
      .toEqual(['Overview', 'Submissions', 'Players', 'Questions', 'Sessions', 'Activity', 'Resources']);
    expect(el().textContent).toContain('3 / 4');
    expect(el().textContent).toContain('Find the admin');
    expect(el().querySelector('app-points-chart')).not.toBeNull();
  });

  it('puts the lab run controls beside the copies and starts the lab from there', async () => {
    environment = {
      labId: 'def1', labName: 'Hunt', labType: 'VIRTUAL_MACHINE', mode: 'PER_PLAYER', status: 'NOT_RUNNING', trackerId: null, tracker: null,
      canControl: true, note: null, copiesRunning: 0, copies: [], ownedCopies: true, labState: 'STOPPED', labStartedAt: null,
      labRun: { state: 'STOPPED', changedAt: null, changedBy: null, autoRun: true, opensAt: null, closesAt: null, pauseStopsAnswers: true,
        session: null },
    };
    try {
      await create('FACILITATOR', undefined, { ...overview, environmentMode: 'PER_PLAYER' });
      expect(playApi.labEnvironment).toHaveBeenCalledWith('r1');
      expect(el().querySelector('app-lab-run .state')!.textContent).toContain('Not started');
      playApi.startLab.and.returnValue(of({ successful: true, message: 'Lab started', environment: null }));
      button('Start lab').click();
      await settle();
      expect(playApi.startLab).toHaveBeenCalledWith('r1');
    } finally {
      environment = null;
    }
  });

  it('shows how long each running copy has, and why a paused one stopped', async () => {
    const lab = { id: 'def1', name: 'Hunt', copyLifetimeMinutes: 60, extendMinutes: 15, maxExtensions: 1 };
    const red = { id: 't1', labStatus: LabStatus.ACTIVE, labStarted: lab, extensionsUsed: 0,
      expiresAt: new Date(Date.now() + 40 * 60_000).toISOString(), lastActivityAt: new Date().toISOString() };
    const blue = { ...red, id: 't2', labStatus: LabStatus.PAUSED, expiresAt: null, autoPauseReason: 'Paused after 1 h' };
    const copy = { teamId: null, solo: false, members: 2, server: 'pve-a', serverOnline: true, startsOn: 'pve-a' };
    await create('FACILITATOR', undefined, { ...overview, environmentMode: 'PER_TEAM', copies: [
      { ...copy, target: 'team:red', label: 'Red', status: 'RUNNING', trackerId: 't1', tracker: red },
      { ...copy, target: 'team:blue', label: 'Blue', status: 'PAUSED', trackerId: 't2', tracker: blue },
    ] });
    const rows = [...el().querySelectorAll('.copy')].map(row => row.textContent!.replace(/\s+/g, ' ').trim());
    expect(rows[0]).toContain('Pauses in 40 m');
    expect(rows[1]).toContain('Paused after 1 h');
  });

  it('marks near misses in Submissions and gives credit for one', async () => {
    await create();
    await tab('Submissions');
    const row = el().querySelector('tr.near')!;
    expect(row.textContent).toContain('Near miss');
    expect(row.textContent).toContain('Wrong letter case');
    expect(el().querySelectorAll('tr.near').length).toBe(1);
    api.overview.calls.reset();
    api.submissions.calls.reset();

    button('Give credit', row).click();
    await settle();
    expect(dialog.open).toHaveBeenCalledWith(CreditDialogComponent, jasmine.objectContaining({
      data: jasmine.objectContaining({ labId: 'r1', submissionId: 'a1:0', teamCredit: 'SHARED_SOLVES', nearMiss: near.nearMiss }),
    }));
    // The change reloads the open tab
    expect(api.submissions).toHaveBeenCalled();
  });

  it('accepts an answer from a submission', async () => {
    await create();
    await tab('Submissions');
    button('Accept this answer', el().querySelector('tr.near')!).click();
    await settle();
    expect(dialog.open).toHaveBeenCalledWith(AcceptAnswerDialogComponent, jasmine.objectContaining({
      data: jasmine.objectContaining({ questionId: 'q1', answer: 'admin', submissionId: 'a1:0' }),
    }));
  });

  it('filters submissions by result', async () => {
    await create();
    await tab('Submissions');
    button('Near misses').click();
    await settle();
    expect(api.submissions).toHaveBeenCalledWith('r1', jasmine.objectContaining({ result: 'near', page: 0 }));
  });

  it('drills into a player and starts them over with their copy in the dialog', async () => {
    await create();
    await tab('Players');
    expect(el().textContent).toContain('Night Owls');
    (el().querySelector('tbody tr.click') as HTMLElement).click();
    await settle();
    expect(api.player).toHaveBeenCalledWith('r1', 'u2');
    expect(el().textContent).toContain('Points history');
    expect(el().textContent!.replace(/\s+/g, ' ')).toContain("Works in Night Owls's copy Running · shared with ana");
    dialog.open.and.returnValue({ afterClosed: () => of({ message: 'hwalsh starts over', rebuildFailed: false }) });
    button('Start over').click();
    await settle();
    expect(dialog.open).toHaveBeenCalledWith(StartOverDialogComponent, jasmine.objectContaining({
      data: jasmine.objectContaining({ labId: 'r1', userId: 'u2', username: 'hwalsh', points: 40, copy: detail.copy }),
    }));
    button('All players').click();
    await settle();
    expect(el().textContent).toContain('Award points');
  });

  it('keeps the open player through a failed reload and goes back to the list only when they are gone', async () => {
    await create();
    await tab('Players');
    (el().querySelector('tbody tr.click') as HTMLElement).click();
    await settle();
    const actions = fixture.debugElement.injector.get(ManageActions);
    api.player.and.returnValue(throwError(() => new HttpErrorResponse({ status: 502 })));
    actions.changed();
    await settle();
    expect(el().textContent).toContain('Points history');
    expect(el().textContent).toContain('Could not refresh');
    api.player.and.returnValue(of(detail));
    actions.changed();
    await settle();
    expect(el().textContent).not.toContain('Could not refresh');
    api.player.and.returnValue(throwError(() => new HttpErrorResponse({ status: 404 })));
    actions.changed();
    await settle();
    expect(el().textContent).not.toContain('Points history');
  });

  it('gives a locked-out player another try and still resets one question', async () => {
    await create();
    await tab('Players');
    (el().querySelector('tbody tr.click') as HTMLElement).click();
    await settle();
    const row = el().querySelector('tbody tr')!;
    expect(row.textContent).toContain('Out of attempts');
    expect(row.textContent!.replace(/\s+/g, ' ')).toContain('3 / 3');
    button('Give another try', row).click();
    await settle();
    expect(dialog.open).toHaveBeenCalledWith(GiveAttemptsDialogComponent, jasmine.objectContaining({
      data: jasmine.objectContaining({ labId: 'r1', userId: 'u2', questionId: 'q1', attempts: 3, attemptLimit: 3, lockedOut: true }),
    }));
    button('Reset', row).click();
    await settle();
    expect(dialog.open).toHaveBeenCalledWith(ResetDialogComponent, jasmine.objectContaining({
      data: jasmine.objectContaining({ questionId: 'q1' }),
    }));
  });

  it('removes a player from their detail and rebuilds their copy after the confirm step', async () => {
    await create();
    await tab('Players');
    (el().querySelector('tbody tr.click') as HTMLElement).click();
    await settle();
    button('Remove or ban').click();
    await settle();
    expect(dialog.open).toHaveBeenCalledWith(PlayerStatusDialogComponent, jasmine.objectContaining({
      data: jasmine.objectContaining({ userId: 'u2', current: 'JOINED', to: 'out' }),
    }));

    confirm.open.and.returnValue(of('confirm'));
    playApi.environmentAction.and.returnValue(of({ successful: true, message: 'Copy rebuilt', environment: null }));
    button('Rebuild copy').click();
    await settle();
    expect(confirm.open).toHaveBeenCalledWith(jasmine.objectContaining({ title: "Rebuild Night Owls's copy?" }));
    expect(confirm.open.calls.mostRecent().args[0].message).toContain('Used by hwalsh and ana');
    expect(playApi.environmentAction).toHaveBeenCalledWith('r1', 'rebuild', 'team:t1');
  });

  it('marks removed and banned players and lets them back in from the list', async () => {
    const out: ManagePlayers = { ...players, players: [{ ...players.players[0], status: 'BANNED' },
      { ...players.players[0], userId: 'u4', username: 'ana', status: 'JOINED' }] };
    await create('FACILITATOR', undefined, overview, out);
    await tab('Players');
    const rows = [...el().querySelectorAll('tbody tr.click')];
    expect(rows[0].classList).toContain('out');
    expect(rows[0].textContent).toContain('Banned');
    expect(rows[1].textContent).not.toContain('Banned');
    expect(button('Let back in', rows[1])).toBeUndefined();
    button('Lift ban', rows[0]).click();
    await settle();
    expect(dialog.open).toHaveBeenCalledWith(PlayerStatusDialogComponent, jasmine.objectContaining({
      data: jasmine.objectContaining({ userId: 'u2', current: 'BANNED', to: 'in' }),
    }));
    // The undo does not open the player
    expect(api.player).not.toHaveBeenCalled();
  });

  it('rebuilds a copy from the overview', async () => {
    const lab = { id: 'def1', name: 'Hunt', copyLifetimeMinutes: 60, extendMinutes: 15, maxExtensions: 1 };
    const red = { id: 't1', labStatus: LabStatus.ACTIVE, labStarted: lab, extensionsUsed: 0, expiresAt: null };
    await create('FACILITATOR', undefined, { ...overview, environmentMode: 'PER_TEAM', copies: [
      { target: 'team:red', label: 'Red', teamId: 'red', solo: false, members: 2, status: 'RUNNING', trackerId: 't1', tracker: red,
        server: 'pve-a', serverOnline: true },
      { target: 'solo', label: 'Solo copy', teamId: null, solo: true, members: 1, status: 'NOT_RUNNING', trackerId: null, tracker: null },
    ] });
    const rows = [...el().querySelectorAll('.copy')];
    expect(button('Rebuild', rows[1])).toBeUndefined();
    confirm.open.and.returnValue(of('cancel'));
    button('Rebuild', rows[0]).click();
    await settle();
    expect(confirm.open.calls.mostRecent().args[0].message).toContain('2 people work in it');
    expect(playApi.environmentAction).not.toHaveBeenCalled();
  });

  it('keeps a spinner on every copy still rebuilding', async () => {
    const lab = { id: 'def1', name: 'Hunt', copyLifetimeMinutes: 60, extendMinutes: 15, maxExtensions: 1 };
    const tracker = (id: string) => ({ id, labStatus: LabStatus.ACTIVE, labStarted: lab, extensionsUsed: 0, expiresAt: null });
    await create('FACILITATOR', undefined, { ...overview, environmentMode: 'PER_TEAM', copies: [
      { target: 'team:red', label: 'Red', teamId: 'red', solo: false, members: 2, status: 'RUNNING', trackerId: 't1', tracker: tracker('t1'),
        server: 'pve-a', serverOnline: true },
      { target: 'team:blue', label: 'Blue', teamId: 'blue', solo: false, members: 2, status: 'RUNNING', trackerId: 't2', tracker: tracker('t2'),
        server: 'pve-a', serverOnline: true },
    ] });
    confirm.open.and.returnValue(of('confirm'));
    const red = new Subject<EnvironmentActionResult>();
    const blue = new Subject<EnvironmentActionResult>();
    playApi.environmentAction.and.returnValues(red, blue);
    const rebuild = (i: number) => [...el().querySelectorAll('.copy')][i].querySelector<HTMLButtonElement>('button')!;
    rebuild(0).click();
    await settle();
    rebuild(1).click();
    await settle();
    expect([rebuild(0).disabled, rebuild(1).disabled]).toEqual([true, true]);
    red.next({ successful: true, message: 'Rebuilt', environment: null });
    red.complete();
    await settle();
    expect([rebuild(0).disabled, rebuild(1).disabled]).toEqual([false, true]);
  });

  it('awards a team from the Teams list', async () => {
    await create();
    await tab('Players');
    button('Award').click();
    await settle();
    expect(dialog.open).toHaveBeenCalledWith(AwardDialogComponent, jasmine.objectContaining({
      data: jasmine.objectContaining({ roomId: 'r1', teamId: 't1' }),
    }));
  });

  it('shows common wrong answers and links authors to edit the question', async () => {
    await create('ADMIN');
    await tab('Questions');
    expect(el().textContent).toContain('Most common wrong answers');
    expect(el().textContent).toContain('3× by 2');
    expect(el().querySelector('a[href^="/build/labs/r1"]')).not.toBeNull();
    button('Accept').click();
    await settle();
    expect(dialog.open).toHaveBeenCalledWith(AcceptAnswerDialogComponent, jasmine.objectContaining({
      data: jasmine.objectContaining({ answer: 'admin', players: 2 }),
    }));
  });

  it('hides question editing from facilitators', async () => {
    await create('FACILITATOR');
    await tab('Questions');
    expect(el().querySelector('a[href^="/build/labs/r1"]')).toBeNull();
  });

  it('filters the activity feed', async () => {
    await create();
    await tab('Activity');
    expect(el().querySelectorAll('.feed-item').length).toBe(3);
    button('Staff').click();
    await settle();
    expect(el().querySelectorAll('.feed-item').length).toBe(1);
    expect(el().textContent).toContain('gave hwalsh credit');
  });

  it('reloads when the lab changes elsewhere', async () => {
    await create();
    api.overview.calls.reset();
    socket.next({ type: 'roomActivity', roomId: 'other' });
    socket.next({ type: 'roomActivity', roomId: 'r1' });
    await new Promise(resolve => setTimeout(resolve, 900));
    await settle();
    expect(api.overview).toHaveBeenCalledTimes(1);
  });

  it('opens a compose box for this lab, with Everyone only for admins', async () => {
    await create();
    expect(el().querySelector('app-announcement-compose')).toBeNull();
    button('Announce').click();
    await settle();
    expect(el().querySelector('app-announcement-compose textarea')!.getAttribute('placeholder')).toContain('Winter Range');
    expect(el().querySelector('[aria-label="Send to"]')).toBeNull();

    TestBed.resetTestingModule();
    await create('ADMIN');
    button('Announce').click();
    await settle();
    expect(el().querySelector('[aria-label="Send to"]')!.textContent).toContain('Everyone');
  });

  it('tells people who do not run the lab', async () => {
    await create('MEMBER', throwError(() => new HttpErrorResponse({ status: 403 })));
    expect(el().textContent).toContain('Only the lab\'s facilitators and admins manage it');
    expect(el().querySelector('[role=tab]')).toBeNull();
  });
});
