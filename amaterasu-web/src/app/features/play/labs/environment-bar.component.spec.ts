import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { HttpErrorResponse } from '@angular/common/http';
import { Subject, of } from 'rxjs';
import { LabStatus } from '../../../enums/lab-status.enum';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { PlayApiService } from '../data/play-api.service';
import { EnvironmentActionResult, EnvironmentCopy, EnvironmentView } from '../data/play.models';
import { EnvironmentBarComponent, FAILED_NOTE, PAUSED_NOTE, WAITING_NOTE, ordinal } from './environment-bar.component';

describe('EnvironmentBarComponent', () => {
  let fixture: ComponentFixture<EnvironmentBarComponent>;
  let api: jasmine.SpyObj<PlayApiService>;
  let confirm: jasmine.SpyObj<ConfirmService>;

  const running = {
    id: 't1', labStatus: LabStatus.ACTIVE, roomId: 'lab1', labStarted: { id: 'def1', name: 'Hunt', labType: 'VIRTUAL_MACHINE' },
    vms: [{ vmid: 150, name: 'bastion', status: 'running', role: 'bastion', ciuser: 'player', guestAgent: true, ready: true,
      accessAddress: '10.0.0.77', labSubnet: '172.16.0.0/24' }],
  };
  const copy = (patch: Partial<EnvironmentCopy> = {}): EnvironmentCopy => ({
    target: 'shared', label: 'Shared copy', teamId: null, solo: false, members: 0, status: 'NOT_RUNNING', trackerId: null,
    tracker: null, ...patch,
  });
  const view = (patch: Partial<EnvironmentView> = {}): EnvironmentView => ({
    labId: 'def1', labName: 'Hunt', labType: 'VIRTUAL_MACHINE', mode: 'SHARED', status: 'NOT_RUNNING', trackerId: null,
    tracker: null, copyLabel: 'Shared copy', canControl: true, note: null, copiesRunning: 0, copies: [copy()], ...patch,
  });

  function render(environment: EnvironmentView) {
    api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['environmentAction', 'access', 'extendCopy', 'leaveLine', 'join',
      'startLab', 'pauseLab', 'stopLab']);
    confirm = jasmine.createSpyObj<ConfirmService>('ConfirmService', ['open']);
    TestBed.configureTestingModule({
      imports: [EnvironmentBarComponent],
      providers: [
        provideRouter([]),
        { provide: PlayApiService, useValue: api },
        { provide: ConfirmService, useValue: confirm },
        { provide: ToastService, useValue: jasmine.createSpyObj('ToastService', ['success', 'show', 'error']) },
      ],
    });
    fixture = TestBed.createComponent(EnvironmentBarComponent);
    fixture.componentRef.setInput('labId', 'lab1');
    fixture.componentRef.setInput('environment', environment);
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const labels = () => [...el().querySelectorAll('.actions .btn')].map(b => b.textContent!.trim());
  const copyButtons = (target: string) =>
    [...el().querySelectorAll<HTMLElement>(`.copy[data-target="${target}"] .btn`)];
  const copyLabels = (target: string) => copyButtons(target).map(b => b.textContent!.trim());
  /** Copies that never started are behind the Not started filter; All shows every one. */
  const showAll = () => {
    el().querySelector<HTMLButtonElement>('[data-filter="all"]')!.click();
    fixture.detectChanges();
  };

  it('offers an admin Start on the shared copy, and shows Starting while it runs', async () => {
    render(view());
    expect(el().textContent).toContain('Not running');
    expect(copyLabels('shared')).toEqual(['Start']);
    api.environmentAction.and.returnValue(of({ successful: true, message: 'Environment started',
      environment: view({ trackerId: 't1', tracker: running, status: 'RUNNING',
        copies: [copy({ trackerId: 't1', tracker: running, status: 'RUNNING' })] }) }));
    const emitted: EnvironmentView[] = [];
    fixture.componentInstance.changed.subscribe(env => emitted.push(env));
    copyButtons('shared')[0].click();
    await fixture.whenStable();
    expect(api.environmentAction).toHaveBeenCalledWith('lab1', 'start', 'shared');
    expect(emitted[0].status).toBe('RUNNING');
  });

  it('names the server each copy is on, and offers a fresh start elsewhere when it is offline', async () => {
    const failed = { ...running, labStatus: LabStatus.FAILED };
    render(view({ startsOn: 'proxmox-mock', copies: [copy({ trackerId: 't1', tracker: failed, status: 'FAILED',
      server: 'proxmox2', serverOnline: false, startsOn: 'proxmox2', freshOn: 'proxmox-mock' })] }));
    expect(el().querySelector('.copy .on')!.textContent).toContain('proxmox2 (offline)');
    expect(el().querySelector('.placement')).toBeNull();
    expect(copyLabels('shared')[0]).toBe('Start fresh on proxmox-mock');
    confirm.open.and.returnValue(of('confirm'));
    api.environmentAction.and.returnValue(of({ successful: true, message: 'Environment started', environment: null }));
    copyButtons('shared')[0].click();
    await fixture.whenStable();
    expect(api.environmentAction).toHaveBeenCalledWith('lab1', 'start', 'shared', true);
  });

  it('retries a failed copy on its own server when that server is up', () => {
    const failed = { ...running, labStatus: LabStatus.FAILED };
    render(view({ cannotStart: 'No online Proxmox node has every template', copies: [copy({ trackerId: 't1', tracker: failed,
      status: 'FAILED', server: 'proxmox2', serverOnline: true, startsOn: 'proxmox2' })] }));
    expect(copyLabels('shared')[0]).toBe('Start again');
    expect(copyButtons('shared')[0].hasAttribute('disabled')).toBeFalse();
  });

  it('lists the servers the environment can run on, ready ones first', () => {
    const fit = (f: string) => ({ labId: 'def1', labName: 'Hunt', labType: 'VIRTUAL_MACHINE', published: true, fit: f as never,
      templates: [], missing: [], note: null });
    render(view({ servers: [
      { serverId: 's2', serverName: 'proxmox2', serverType: 'PROXMOX', online: false, noNewLabs: false, problem: null, environments: [fit('OFFLINE')] },
      { serverId: 's1', serverName: 'proxmox-mock', serverType: 'PROXMOX', online: true, noNewLabs: false, problem: null, environments: [fit('READY')] },
    ] }));
    const chips = [...el().querySelectorAll('.runs .chip')].map(c => c.textContent!.replace(/\s+/g, ' ').trim());
    expect(chips).toEqual(['proxmox-mock', 'proxmox2· Offline']);
  });

  it('says which server a new copy starts on, or why none can and holds Start back', () => {
    render(view({ startsOn: 'proxmox-mock' }));
    expect(el().querySelector('.placement')!.textContent).toContain('New copies start on proxmox-mock');
    expect(copyButtons('shared')[0].hasAttribute('disabled')).toBeFalse();

    TestBed.resetTestingModule();
    const why = 'No online Proxmox node has every template Hunt needs: proxmox2 is missing template 9006.';
    render(view({ cannotStart: why }));
    expect(el().querySelector('.placement')!.textContent).toContain(why);
    expect(copyButtons('shared')[0].hasAttribute('disabled')).toBeTrue();
  });

  it('says about how many more copies fit and what one needs', () => {
    render(view({ startsOn: 'proxmox-mock', capacity: { memoryGb: 3, cpuCores: 1, declared: false, moreCopies: 1 } }));
    expect(el().querySelector('.capacity')!.textContent).toContain('About 1 more copy fits · Each copy: 3 GB, 1 core');

    TestBed.resetTestingModule();
    render(view({ capacity: { memoryGb: 3, cpuCores: 4, declared: true, moreCopies: 0 } }));
    expect(el().querySelector('.capacity')!.textContent).toContain('No more copies fit right now · Each copy: 3 GB, 4 cores');

    TestBed.resetTestingModule();
    render(view({}));
    expect(el().querySelector('.capacity')).toBeNull();
  });

  it('leaves out where new copies start once the copy is running', () => {
    render(view({ trackerId: 't1', tracker: running, status: 'RUNNING', startsOn: 'proxmox-mock',
      copies: [copy({ trackerId: 't1', tracker: running, status: 'RUNNING' })] }));
    expect(el().querySelector('.placement')).toBeNull();
  });

  it('gives a running copy Open console, the login line and Pause and Stop for the admin', () => {
    render(view({ trackerId: 't1', tracker: running, status: 'RUNNING',
      copies: [copy({ trackerId: 't1', tracker: running, status: 'RUNNING' })] }));
    expect(el().textContent).toContain('Running');
    expect(labels()).toEqual(['Open console', 'Details']);
    expect(copyLabels('shared')).toEqual(['Pause', 'Stop', 'Details']);
    expect(el().textContent).toContain('ssh player@10.0.0.77');
    expect(el().querySelector('[data-testid="password"]')!.textContent).toContain('••••');
  });

  it('asks for the name before stopping and can pause instead', async () => {
    render(view({ trackerId: 't1', tracker: running, status: 'RUNNING',
      copies: [copy({ trackerId: 't1', tracker: running, status: 'RUNNING' })] }));
    confirm.open.and.returnValue(of('alternative'));
    api.environmentAction.and.returnValue(of({ successful: true, message: 'Environment paused', environment: null }));
    copyButtons('shared').find(b => b.textContent!.includes('Stop'))!.click();
    await fixture.whenStable();
    expect(confirm.open).toHaveBeenCalledWith(jasmine.objectContaining({ typeToConfirm: 'Hunt' }));
    expect(api.environmentAction).toHaveBeenCalledWith('lab1', 'pause', 'shared');
  });

  it('lists authors\' test copies apart from the copies, with Stop only', async () => {
    const test = { ...running, id: 't9', roomId: null, testRoomId: 'lab1', testerUserId: 'c1' };
    render(view({ mode: 'PER_PLAYER', copyLabel: 'Your copy', copies: [], copiesRunning: 0, testCopies: [
      copy({ target: 'test:c1', label: 'Test copy · aokafor', trackerId: 't9', tracker: test, status: 'RUNNING', server: 'pve-a',
        serverOnline: true, userId: 'c1' }),
    ] }));
    const row = el().querySelector('.test-copy[data-target="test:c1"]')!;
    expect(row.textContent).toContain('Test copy · aokafor');
    expect(row.textContent).toContain('Running');
    expect([...row.querySelectorAll('.btn')].map(b => b.textContent!.trim())).toEqual(['Stop']);
    expect(el().querySelector('.copy[data-target="test:c1"]')).toBeNull();

    confirm.open.and.returnValue(of('confirm'));
    api.environmentAction.and.returnValue(of({ successful: true, message: 'Stopped', environment: null }));
    row.querySelector<HTMLButtonElement>('.btn')!.click();
    await fixture.whenStable();
    expect(confirm.open.calls.mostRecent().args[0].title).toBe('Stop Test copy · aokafor?');
    expect(api.environmentAction).toHaveBeenCalledWith('lab1', 'stop', 'test:c1');
  });

  it('rebuilds a deployed copy on its server after saying what is lost', async () => {
    const red = { ...running, id: 't2', roomId: null, labOwner: { id: 'red' } };
    render(view({ mode: 'PER_TEAM', copyLabel: 'Solo copy', copies: [
      copy({ target: 'team:red', label: 'Red', teamId: 'red', members: 3, trackerId: 't2', tracker: red, status: 'RUNNING',
        server: 'pve-a', serverOnline: true }),
      copy({ target: 'solo', label: 'Solo copy', solo: true, members: 1 }),
    ] }));
    showAll();
    expect(copyLabels('team:red')).toEqual(['Pause', 'Stop', 'Rebuild', 'Details']);
    expect(copyLabels('solo')).toEqual(['Start']);
    confirm.open.and.returnValue(of('confirm'));
    api.environmentAction.and.returnValue(of({ successful: true, message: 'Copy rebuilt', environment: null }));
    copyButtons('team:red').find(b => b.textContent!.includes('Rebuild'))!.click();
    await fixture.whenStable();
    const asked = confirm.open.calls.mostRecent().args[0];
    expect(asked.title).toBe('Rebuild Red?');
    expect(asked.message).toContain('on pve-a');
    expect(asked.message).toContain('Scores and answers stay');
    expect(asked.message).toContain('3 people work in it');
    expect(api.environmentAction).toHaveBeenCalledWith('lab1', 'rebuild', 'team:red');
  });

  it('gives a player no buttons while the lab waits for their instructor', () => {
    render(view({ mode: 'PER_TEAM', copyLabel: "Red's copy", canControl: false, copies: [], labState: 'STOPPED' }));
    expect(el().querySelectorAll('button').length).toBe(0);
    expect(labels()).toEqual([]);
    expect(el().querySelector('.lab-state')!.textContent).toContain(WAITING_NOTE);
    expect(el().textContent).toContain("Red's copy");
  });

  it('says the lab is waiting only once when the server sends the same note', () => {
    render(view({ mode: 'SHARED', canControl: false, copies: [], labState: 'STOPPED', note: WAITING_NOTE }));
    expect(el().textContent!.split(WAITING_NOTE).length - 1).toBe(1);
    expect(el().querySelector('.server-note')).toBeNull();
  });

  it("shows a player their running copy's access, still without lifecycle buttons", () => {
    render(view({ trackerId: 't1', tracker: running, status: 'RUNNING', canControl: false, copies: [], labState: 'RUNNING' }));
    expect(el().textContent).toContain('ssh player@10.0.0.77');
    expect([...el().querySelectorAll('button')].map(b => b.textContent!.trim())).not.toContain('Stop');
  });

  it('offers a player Open console on the shared copy only when the environment allows it', () => {
    render(view({ trackerId: 't1', tracker: running, status: 'RUNNING', canControl: false, copies: [], labState: 'RUNNING' }));
    expect(labels()).toEqual(['Details']);

    TestBed.resetTestingModule();
    const open = { ...running, labStarted: { ...running.labStarted, sharedConsolesForPlayers: true } };
    render(view({ trackerId: 't1', tracker: open, status: 'RUNNING', canControl: false, copies: [], labState: 'RUNNING' }));
    expect(labels()).toEqual(['Open console', 'Details']);

    TestBed.resetTestingModule();
    const own = { ...running, roomId: null, ownerUserId: 'u1' };
    render(view({ mode: 'PER_PLAYER', trackerId: 't1', tracker: own, status: 'RUNNING', canControl: false, copies: [], labState: 'RUNNING' }));
    expect(labels()).toEqual(['Open console', 'Details']);
  });

  it('lists every copy of a per-team lab with its own actions, and no start for every team', () => {
    const red = { ...running, id: 't2', roomId: null, labOwner: { id: 'red' } };
    render(view({ mode: 'PER_TEAM', copyLabel: 'Solo copy', copies: [
      copy({ target: 'team:blue', label: 'Blue', teamId: 'blue', members: 2 }),
      copy({ target: 'team:red', label: 'Red', teamId: 'red', members: 3, trackerId: 't2', tracker: red, status: 'RUNNING' }),
      copy({ target: 'team:green', label: 'Green', teamId: 'green', members: 1 }),
      copy({ target: 'solo', label: 'Solo copy', solo: true, members: 1 }),
    ] }));
    showAll();
    expect(copyLabels('team:blue')).toEqual(['Start']);
    expect(copyLabels('team:red')).toEqual(['Pause', 'Stop', 'Details']);
    expect(copyLabels('solo')).toEqual(['Start']);
    expect(el().textContent).toContain('3 members');
    expect(el().querySelector('.copies-head .btn')).toBeNull();
  });

  describe('copy lifetime', () => {
    const MIN = 60_000;
    const limited = (left: number, patch: object = {}) => ({
      ...running, id: 't2', roomId: null, labOwner: { id: 'red' }, extensionsUsed: 0,
      expiresAt: new Date(Date.now() + left).toISOString(), lastActivityAt: new Date().toISOString(),
      labStarted: { ...running.labStarted, copyLifetimeMinutes: 60, extendMinutes: 15, maxExtensions: 2 }, ...patch,
    });
    const playerView = (tracker: object, patch: Partial<EnvironmentView> = {}) => view({ mode: 'PER_TEAM', copyLabel: "Red's copy",
      canControl: false, copies: [], trackerId: 't2', tracker, status: 'RUNNING', labState: 'RUNNING', joined: true, ...patch });

    it("shows a player how long their team's copy has and lets them extend it near the end", async () => {
      render(playerView(limited(10 * MIN)));
      expect(el().querySelector('.head .lifetime')!.textContent).toContain('Pauses in 10 m');
      const extended = limited(25 * MIN, { extensionsUsed: 1 });
      api.extendCopy.and.returnValue(of(extended));
      const emitted: EnvironmentView[] = [];
      fixture.componentInstance.changed.subscribe(env => emitted.push(env));

      el().querySelector<HTMLButtonElement>('.head .extend')!.click();
      await fixture.whenStable();

      expect(api.extendCopy).toHaveBeenCalledWith('t2');
      expect((emitted[0].tracker as { extensionsUsed: number }).extensionsUsed).toBe(1);
    });

    it('gives players of a shared copy the countdown but not Extend', () => {
      render(playerView(limited(10 * MIN, { roomId: 'lab1' }), { mode: 'SHARED', copyLabel: 'Shared copy' }));
      expect(el().querySelector('.head .lifetime')).not.toBeNull();
      expect(el().querySelector('.head .extend')).toBeNull();
    });

    it('says why a copy was paused on its own, and lets the player resume it', () => {
      render(playerView(limited(0, { labStatus: LabStatus.PAUSED, expiresAt: null, autoPauseReason: 'Paused after 1 h' }),
        { status: 'PAUSED' }));
      expect(el().querySelector('.rejoin')!.textContent).toContain('Paused after 1 h. Your copy is paused; your progress is kept.');
      expect([...el().querySelectorAll('button')].map(b => b.textContent!.trim())).toEqual(['Resume my copy']);
      expect(el().querySelector('.lifetime')).toBeNull();
    });

    it('shows those who run the lab the time left on each copy', () => {
      const blue = limited(40 * MIN, { id: 't3', labOwner: { id: 'blue' } });
      const paused = limited(0, { id: 't4', labOwner: { id: 'green' }, labStatus: LabStatus.PAUSED, autoPauseReason: 'Paused after 30 m idle' });
      render(view({ mode: 'PER_TEAM', copyLabel: 'Solo copy', copies: [
        copy({ target: 'team:blue', label: 'Blue', teamId: 'blue', trackerId: 't3', tracker: blue, status: 'RUNNING' }),
        copy({ target: 'team:green', label: 'Green', teamId: 'green', trackerId: 't4', tracker: paused, status: 'PAUSED' }),
      ] }));
      expect(el().querySelector('.copy[data-target="team:blue"] .lifetime')!.textContent).toContain('Pauses in 40 m');
      expect(el().querySelector('.copy[data-target="team:blue"] .extend')).toBeNull();
      expect(el().querySelector('.copy[data-target="team:green"] .reason')!.textContent).toContain('Paused after 30 m idle');
    });
  });

  describe('a player in a lab their instructor runs', () => {
    const mine = { ...running, id: 'p1', roomId: null, labOwner: { id: 'red' }, remoteServer: { id: 's1', name: 'pve-a' } };
    const player = (patch: Partial<EnvironmentView> = {}) => view({ mode: 'PER_PLAYER', copyLabel: "Red's copy", canControl: false,
      ownedCopies: true, copies: [], copyLimit: 6, copiesRunning: 3, lineLength: 0, linePosition: null, labState: 'RUNNING',
      labStartedAt: '2026-12-09T09:00:00Z', labRun: null, joined: true, ...patch });
    const buttons = () => [...el().querySelectorAll<HTMLButtonElement>('button')].map(b => b.textContent!.trim());

    it('waits for the instructor while the lab is stopped, with no buttons', () => {
      render(player({ labState: 'STOPPED', labStartedAt: null }));
      expect(el().querySelector('.lab-state')!.textContent).toContain('Waiting for your instructor to start this lab.');
      expect(buttons()).toEqual([]);
    });

    it('says the instructor paused the lab, with no buttons', () => {
      const paused = { ...mine, labStatus: LabStatus.PAUSED };
      render(player({ labState: 'PAUSED', trackerId: 'p1', tracker: paused, status: 'PAUSED' }));
      expect(el().querySelector('.lab-state')!.textContent).toContain(PAUSED_NOTE);
      expect(buttons()).toEqual([]);
    });

    it('says the lab is pausing while the instructor pauses it and the copy is still up, with no buttons', () => {
      render(player({ labState: 'PAUSED', trackerId: 'p1', tracker: mine, status: 'RUNNING' }));
      expect(el().querySelector('.lab-state')!.textContent).toContain('Your instructor is pausing this lab.');
      expect(el().querySelector('app-status-badge')!.textContent).toContain('Pausing');
      expect(buttons()).toEqual([]);
      expect(labels()).toEqual(['Details']);
    });

    it('says the lab is stopping while its copies are taken down, with no Join or Resume', () => {
      render(player({ labState: 'STOPPED', trackerId: 'p1', tracker: { ...mine, labStatus: LabStatus.PAUSED }, status: 'PAUSED' }));
      expect(el().querySelector('.lab-state')!.textContent).toContain('Your instructor stopped this lab. Your copy is shutting down.');
      expect(el().querySelector('app-status-badge')!.textContent).toContain('Stopping');
      expect(buttons()).toEqual([]);

      TestBed.resetTestingModule();
      render(player({ labState: 'STOPPED', trackerId: 'p1', tracker: { ...mine, labStatus: LabStatus.STOPPED }, status: 'NOT_RUNNING' }));
      expect(el().querySelector('.lab-state')!.textContent).toContain(WAITING_NOTE);
    });

    it('offers Join in a running lab, and opening it starts nothing', async () => {
      render(player({ joined: false }));
      expect(api.join).not.toHaveBeenCalled();
      const banner = el().querySelector('.join-lab')!;
      expect(banner.textContent).toContain("Join to work in Red's copy.");
      expect(buttons()).toEqual(['Join lab']);
      const starting = player({ trackerId: 'p1', tracker: { ...mine, pendingAction: 'STARTING' }, status: 'STARTING' });
      api.join.and.returnValue(of({ successful: true, message: 'Your copy is starting', environment: starting }));
      const emitted: EnvironmentView[] = [];
      fixture.componentInstance.changed.subscribe(env => emitted.push(env));
      banner.querySelector<HTMLButtonElement>('.btn')!.click();
      await fixture.whenStable();
      expect(api.join).toHaveBeenCalledOnceWith('lab1');
      expect(emitted[0].joined).toBeTrue();
    });

    it('says when joining was refused', async () => {
      render(player({ joined: false }));
      api.join.and.returnValue(of({ successful: false, message: 'Your instructor paused this lab.', environment: null }));
      el().querySelector<HTMLButtonElement>('.join-lab .btn')!.click();
      await fixture.whenStable();
      expect(TestBed.inject(ToastService).show).toHaveBeenCalledWith('Your instructor paused this lab.', 'bad', 6000);
    });

    it('says their copy is starting until it is up, and offers Rejoin when it went away', async () => {
      render(player({ trackerId: 'p1', tracker: { ...mine, pendingAction: 'RESUMING' }, status: 'STARTING' }));
      expect(el().querySelector('.copy-state')!.textContent).toContain('Your copy is starting…');
      expect(buttons()).toEqual([]);

      TestBed.resetTestingModule();
      render(player());
      expect(el().querySelector('.rejoin')!.textContent).toContain('Your copy is not running.');
      api.join.and.returnValue(of({ successful: true, message: 'Your copy is starting', environment: null }));
      el().querySelector<HTMLButtonElement>('.rejoin .btn')!.click();
      await fixture.whenStable();
      expect(api.join).toHaveBeenCalledOnceWith('lab1');
    });

    it('shows how to get in once the copy is up, and no lifecycle buttons', () => {
      render(player({ trackerId: 'p1', tracker: mine, status: 'RUNNING' }));
      expect(el().querySelector('.copy-state')).toBeNull();
      expect(el().textContent).toContain('ssh player@10.0.0.77');
      for (const action of ['Start', 'Start my copy', 'Pause', 'Resume', 'Rebuild', 'Stop']) {
        expect(buttons()).not.toContain(action);
      }
    });

    it('says the servers are full when the line is not for the cap', () => {
      render(player({ linePosition: 1, lineLength: 1, copyLimit: null, copiesRunning: 9 }));
      expect(el().querySelector('.line-wait')!.textContent).toContain("The lab's servers are full, you're 1st in line");
      expect(el().querySelector('.line-wait')!.textContent).toContain('when room frees up');

      TestBed.resetTestingModule();
      render(player({ linePosition: 2, lineLength: 2, copyLimit: 6, copiesRunning: 4 }));
      expect(el().querySelector('.line-wait')!.textContent).toContain("The lab's servers are full, you're 2nd in line");
    });

    it('shows their place in line and lets them leave it', async () => {
      render(player({ linePosition: 2, lineLength: 3, copiesRunning: 6 }));
      const banner = el().querySelector('.line-wait')!;
      expect(banner.getAttribute('role')).toBe('status');
      expect(banner.textContent).toContain("All 6 copies are in use, you're 2nd in line");
      expect(buttons()).toEqual(['Leave line']);
      api.leaveLine.and.returnValue(of({ successful: true, message: 'Left the line', environment: player({ copiesRunning: 6 }) }));
      const emitted: EnvironmentView[] = [];
      fixture.componentInstance.changed.subscribe(env => emitted.push(env));
      el().querySelector<HTMLButtonElement>('.line-wait .btn')!.click();
      await fixture.whenStable();
      expect(api.leaveLine).toHaveBeenCalledWith('lab1', undefined);
      expect(emitted[0].linePosition).toBeNull();
    });

    it('says the copy is starting, not their old place in line, once it was let in', () => {
      render(player({ linePosition: 1, lineLength: 2, copiesRunning: 6, trackerId: 'p1', tracker: { ...mine, pendingAction: 'STARTING' } }));
      expect(el().querySelector('.line-wait')).toBeNull();
      expect(el().querySelector('.copy-state')!.textContent).toContain('Your copy is starting…');
    });

    it("says a copy failed, with the server's note when it has one", () => {
      const failed = { ...mine, labStatus: LabStatus.FAILED };
      render(player({ trackerId: 'p1', tracker: failed, status: 'FAILED' }));
      expect(el().querySelector('.copy-state')!.textContent).toContain(FAILED_NOTE);
      expect(buttons()).toEqual([]);

      TestBed.resetTestingModule();
      render(player({ trackerId: 'p1', tracker: failed, status: 'FAILED', note: 'No server has room for your copy.' }));
      expect(el().querySelector('.copy-state')!.textContent).toContain('No server has room for your copy.');
      expect(el().querySelector('.server-note')).toBeNull();
    });

    it("shows the server's note, such as being removed, instead of a start that will not come", () => {
      render(player({ note: 'You were removed from this lab.', joined: false }));
      expect(el().querySelector('.server-note')!.textContent).toContain('You were removed from this lab.');
      expect(el().querySelector('.copy-state')).toBeNull();
      expect(el().querySelector('.join-lab')).toBeNull();
      expect(buttons()).toEqual([]);
    });

    it('counts 1st, 2nd, 3rd, 11th and 22nd', () => {
      expect([1, 2, 3, 4, 11, 12, 13, 21, 22, 101].map(ordinal)).toEqual(['1st', '2nd', '3rd', '4th', '11th', '12th', '13th', '21st', '22nd', '101st']);
    });
  });

  describe('those who run the lab', () => {
    const labRun = { state: 'STOPPED' as const, changedAt: null, changedBy: null, autoRun: true, opensAt: null, closesAt: null,
      pauseStopsAnswers: true, session: null };
    const mine = { ...running, id: 'p2', roomId: null, ownerUserId: 'u2' };

    it('get the lab controls beside every copy, including a legacy solo one, and the line by team or player name', async () => {
      render(view({ mode: 'PER_PLAYER', ownedCopies: true, copyLabel: null, labState: 'RUNNING', labRun: { ...labRun, state: 'RUNNING' },
        copies: [
          copy({ target: 'player:u2', label: 'ana', userId: 'u2', members: 1, trackerId: 'p2', tracker: mine, status: 'RUNNING',
            server: 'pve-a', serverOnline: true }),
          copy({ target: 'solo', label: 'Solo copy', solo: true, members: 2 }),
        ],
        line: [{ target: 'team:blue', label: 'Blue', userId: null, teamId: 'blue', since: '2026-12-09T10:00:00Z' },
          { target: 'player:u3', label: 'bo', userId: 'u3', teamId: null, since: '2026-12-09T10:01:00Z' }], lineLength: 2 }));
      expect(el().querySelector('app-lab-run .state')!.textContent).toContain('Running');
      showAll();
      expect(copyLabels('player:u2')).toEqual(['Pause', 'Stop', 'Rebuild', 'Details']);
      expect(copyLabels('solo')).toEqual(['Start']);
      expect(el().querySelector('.copy[data-target="player:u2"]')!.textContent).not.toContain('member');
      expect(el().querySelector('.player')).toBeNull();
      const line = [...el().querySelectorAll('tr.waiting')].map(tr => tr.textContent!.replace(/\s+/g, ' ').trim());
      expect(line[0]).toContain('Blue');
      expect(line[0]).toContain('Waiting · 1st');
      expect(line[1]).toContain('bo');
      expect(line[1]).toContain('Waiting · 2nd');
      api.leaveLine.and.returnValue(of({ successful: true, message: 'Left the line', environment: null }));
      el().querySelector<HTMLElement>('[data-line="team:blue"] .btn')!.click();
      await fixture.whenStable();
      expect(api.leaveLine).toHaveBeenCalledWith('lab1', 'team:blue');
    });

    it('do not get the player states', () => {
      render(view({ labState: 'STOPPED', labRun }));
      expect(el().querySelector('.lab-state')).toBeNull();
      expect(el().querySelector('app-lab-run')).not.toBeNull();
    });
  });

  describe('copies table', () => {
    const red = { ...running, id: 't2', roomId: null, labOwner: { id: 'red' } };
    const many = () => view({ mode: 'PER_PLAYER', ownedCopies: true, copyLabel: null, labState: 'RUNNING', copies: [
      copy({ target: 'team:red', label: 'Red', teamId: 'red', members: 2, trackerId: 't2', tracker: red, status: 'RUNNING', server: 'dockerbox1', serverOnline: true }),
      copy({ target: 'player:u1', label: 'ana', userId: 'u1', members: 1, trackerId: 'p1', tracker: { ...red, id: 'p1' }, status: 'RUNNING', server: 'dockerbox1', serverOnline: true }),
      copy({ target: 'player:u2', label: 'bo', userId: 'u2', members: 1 }),
      copy({ target: 'player:u3', label: 'cy', userId: 'u3', members: 1 }),
      copy({ target: 'player:u4', label: 'di', userId: 'u4', members: 1 }),
    ], line: [{ target: 'player:u4', label: 'di', userId: 'u4', teamId: null, since: '2026-12-09T10:00:00Z' }], lineLength: 1 });
    const rowNames = () => [...el().querySelectorAll('tr.copy th.name strong')].map(n => n.textContent!.trim());

    it('shows copies in use by default and counts the ones that never started', () => {
      render(many());
      expect(rowNames()).toEqual(['Red', 'ana', 'di']);
      expect(el().querySelector('.summary')!.textContent).toContain('2 running · 1 waiting · 2 not started');
      expect(el().querySelector('[data-line="player:u4"]')!.textContent).toContain('Waiting · 1st');
      el().querySelector<HTMLButtonElement>('[data-filter="notStarted"]')!.click();
      fixture.detectChanges();
      expect(rowNames()).toEqual(['bo', 'cy']);
    });

    it('narrows to teams or players', () => {
      render(many());
      [...el().querySelectorAll<HTMLButtonElement>('.filters button')].find(b => b.textContent!.trim() === 'Teams')!.click();
      fixture.detectChanges();
      expect(rowNames()).toEqual(['Red']);
    });

    it('offers to show the copies that never started when nothing is in use', () => {
      render(view({ mode: 'PER_PLAYER', ownedCopies: true, copyLabel: null, copies: [
        copy({ target: 'player:u2', label: 'bo', userId: 'u2', members: 1 })] }));
      expect(rowNames()).toEqual([]);
      const empty = el().querySelector('.empty')!;
      expect(empty.textContent).toContain('No copy is running or waiting.');
      empty.querySelector<HTMLButtonElement>('button')!.click();
      fixture.detectChanges();
      expect(rowNames()).toEqual(['bo']);
    });

    it('pauses every selected running copy in turn', async () => {
      render(many());
      el().querySelector<HTMLInputElement>('thead input[type="checkbox"]')!.click();
      fixture.detectChanges();
      const bulk = [...el().querySelectorAll<HTMLButtonElement>('.bulk .btn')].map(b => b.textContent!.trim());
      expect(bulk).toEqual(['Pause 2', 'Stop 2', 'Rebuild 2', 'Clear']);
      api.environmentAction.and.returnValue(of({ successful: true, message: 'Environment paused', environment: null }));
      el().querySelector<HTMLButtonElement>('.bulk .btn')!.click();
      await fixture.whenStable();
      expect(api.environmentAction.calls.allArgs()).toEqual([['lab1', 'pause', 'team:red'], ['lab1', 'pause', 'player:u1']]);
    });

    it('asks once before stopping several copies', async () => {
      render(many());
      el().querySelector<HTMLInputElement>('thead input[type="checkbox"]')!.click();
      fixture.detectChanges();
      confirm.open.and.returnValue(of('confirm'));
      api.environmentAction.and.returnValue(of({ successful: true, message: 'Environment stopped', environment: null }));
      [...el().querySelectorAll<HTMLButtonElement>('.bulk .btn')].find(b => b.textContent!.includes('Stop'))!.click();
      await fixture.whenStable();
      expect(confirm.open).toHaveBeenCalledTimes(1);
      expect(confirm.open.calls.mostRecent().args[0]).toEqual(jasmine.objectContaining({ title: 'Stop 2 copies of Hunt?', typeToConfirm: 'Hunt' }));
      expect(api.environmentAction.calls.allArgs()).toEqual([['lab1', 'stop', 'team:red'], ['lab1', 'stop', 'player:u1']]);
    });

    it('holds copy actions back while the whole lab is stopping', () => {
      render({ ...many(), labRun: { state: 'STOPPED', changedAt: null, changedBy: null, autoRun: false, opensAt: null, closesAt: null,
        pauseStopsAnswers: true, session: null, ...({ busy: 'STOPPING' } as object) } });
      expect(copyLabels('team:red')).toEqual(['Stopping lab…']);
      expect(copyButtons('team:red')[0].hasAttribute('disabled')).toBeTrue();
      el().querySelector<HTMLInputElement>('thead input[type="checkbox"]')!.click();
      fixture.detectChanges();
      expect(el().querySelectorAll('.bulk .btn').length).toBe(1);
    });

    describe('bulk actions', () => {
      const fleet = (n: number) => view({ mode: 'PER_PLAYER', ownedCopies: true, copyLabel: null, labState: 'RUNNING',
        copies: Array.from({ length: n }, (_, i) => copy({ target: `player:p${i}`, label: `p${i}`, userId: `p${i}`, members: 1,
          trackerId: `tp${i}`, tracker: { ...red, id: `tp${i}` }, status: 'RUNNING', server: 'dockerbox1', serverOnline: true })) });
      const selectAll = () => {
        el().querySelector<HTMLInputElement>('thead input[type="checkbox"]')!.click();
        fixture.detectChanges();
      };
      const bulkButton = (label: string) => [...el().querySelectorAll<HTMLButtonElement>('.bulk .btn')].find(b => b.textContent!.includes(label))!;
      const flush = async () => {
        for (let i = 0; i < 5; i++) await Promise.resolve();
        fixture.detectChanges();
      };

      afterEach(() => sessionStorage.removeItem('amaterasu.bulk.lab1'));

      it('runs four at a time, shows how far it got and the queued rows, and goes on past a failure', async () => {
        render(fleet(6));
        const replies = new Map<string, Subject<EnvironmentActionResult>>();
        api.environmentAction.and.callFake(((_lab: string, _action: string, target: string) => {
          const reply = new Subject<EnvironmentActionResult>();
          replies.set(target, reply);
          return reply;
        }) as never);
        selectAll();
        bulkButton('Pause').click();
        await flush();
        expect(replies.size).toBe(4);
        expect(el().querySelector('.bulk')!.textContent).toContain('Pausing · 0 of 6 done');
        expect(copyLabels('player:p5')).toEqual(['Queued']);
        const fail = replies.get('player:p0')!;
        fail.error(new HttpErrorResponse({ status: 409, error: { message: 'Another action is already running' } }));
        await flush();
        expect(replies.size).toBe(5);
        expect(el().querySelector('.bulk')!.textContent).toContain('1 of 6 done');
        expect(el().querySelector('[data-target="player:p0"] .bulk-failed')!.textContent).toContain('Another action is already running');
        for (const target of ['player:p1', 'player:p2', 'player:p3', 'player:p4']) {
          replies.get(target)!.next({ successful: true, message: 'Paused', environment: null });
          replies.get(target)!.complete();
          await flush();
        }
        expect(replies.size).toBe(6);
        replies.get('player:p5')!.next({ successful: true, message: 'Paused', environment: null });
        replies.get('player:p5')!.complete();
        await flush();
        expect(el().querySelector('.bulk')).toBeNull();
        const toast = TestBed.inject(ToastService) as jasmine.SpyObj<ToastService>;
        expect(toast.show).toHaveBeenCalledWith('Paused 5 of 6 copies. Did not work: p0.', 'bad', 10000);
        expect(toast.show).toHaveBeenCalledTimes(1);
      });

      it('asks the browser before a reload drops copies not sent yet, and says which after one', async () => {
        render(fleet(6));
        api.environmentAction.and.returnValue(new Subject<EnvironmentActionResult>());
        selectAll();
        bulkButton('Pause').click();
        await flush();
        const unload = new Event('beforeunload', { cancelable: true }) as BeforeUnloadEvent;
        (fixture.componentInstance as unknown as { beforeUnload(event: BeforeUnloadEvent): void }).beforeUnload(unload);
        expect(unload.defaultPrevented).toBeTrue();
        expect(JSON.parse(sessionStorage.getItem('amaterasu.bulk.lab1')!)).toEqual({ action: 'pause', labels: ['p4', 'p5'] });

        TestBed.resetTestingModule();
        render(fleet(6));
        expect(el().querySelector('.interrupted')!.textContent).toContain('Not paused: p4, p5.');
        [...el().querySelectorAll<HTMLButtonElement>('.interrupted .btn')][0].click();
        fixture.detectChanges();
        expect(el().querySelector('.interrupted')).toBeNull();
        expect(sessionStorage.getItem('amaterasu.bulk.lab1')).toBeNull();
      });

      it('drops the selection when the search or the teams and players switch changes', () => {
        const env = many();
        env.copies = [...env.copies!, ...Array.from({ length: 6 }, (_, i) =>
          copy({ target: `player:x${i}`, label: `extra${i}`, userId: `x${i}`, members: 1 }))];
        render(env);
        selectAll();
        expect(el().querySelector('.bulk strong')!.textContent).toContain('2 selected');
        const search = el().querySelector<HTMLInputElement>('input[type="search"]')!;
        search.value = 'ana';
        search.dispatchEvent(new Event('input'));
        fixture.detectChanges();
        expect(el().querySelector('.bulk')).toBeNull();
        search.value = '';
        search.dispatchEvent(new Event('input'));
        fixture.detectChanges();
        selectAll();
        [...el().querySelectorAll<HTMLButtonElement>('.filters button')].find(b => b.textContent!.trim() === 'Teams')!.click();
        fixture.detectChanges();
        expect(el().querySelector('.bulk')).toBeNull();
      });

      it('asks for the lab name before rebuilding several copies', async () => {
        render(many());
        selectAll();
        confirm.open.and.returnValue(of('cancel'));
        bulkButton('Rebuild').click();
        await fixture.whenStable();
        expect(confirm.open.calls.mostRecent().args[0]).toEqual(jasmine.objectContaining({ title: 'Rebuild 2 copies of Hunt?',
          typeToConfirm: 'Hunt', confirmLabel: 'Rebuild 2 copies' }));
        expect(api.environmentAction).not.toHaveBeenCalled();
      });
    });

    it('finds a team or player by name once the list is long', () => {
      const env = many();
      env.copies = [...env.copies!, ...Array.from({ length: 6 }, (_, i) =>
        copy({ target: `player:x${i}`, label: `extra${i}`, userId: `x${i}`, members: 1 }))];
      render(env);
      const search = el().querySelector<HTMLInputElement>('input[type="search"]')!;
      search.value = 'AN';
      search.dispatchEvent(new Event('input'));
      fixture.detectChanges();
      expect(rowNames()).toEqual(['ana']);
    });
  });
});
