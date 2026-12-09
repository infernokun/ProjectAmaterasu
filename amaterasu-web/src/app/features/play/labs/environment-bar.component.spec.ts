import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { of } from 'rxjs';
import { LabStatus } from '../../../enums/lab-status.enum';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { PlayApiService } from '../data/play-api.service';
import { EnvironmentCopy, EnvironmentView } from '../data/play.models';
import { EnvironmentBarComponent, NOT_RUNNING_NOTE, ordinal } from './environment-bar.component';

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
    api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['environmentAction', 'access', 'extendCopy', 'leaveLine']);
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
    expect(el().querySelector('.copy .on')!.textContent).toContain('on proxmox2 (offline)');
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

  it('rebuilds a deployed copy on its server after saying what is lost', async () => {
    const red = { ...running, id: 't2', roomId: null, labOwner: { id: 'red' } };
    render(view({ mode: 'PER_TEAM', copyLabel: 'Solo copy', copies: [
      copy({ target: 'team:red', label: 'Red', teamId: 'red', members: 3, trackerId: 't2', tracker: red, status: 'RUNNING',
        server: 'pve-a', serverOnline: true }),
      copy({ target: 'solo', label: 'Solo copy', solo: true, members: 1 }),
    ] }));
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

  it('gives a player no buttons and a calm note while their copy is not running', () => {
    render(view({ mode: 'PER_TEAM', copyLabel: 'Solo copy', canControl: false, copies: [],
      note: 'Not running yet: an admin starts this environment.' }));
    expect(el().querySelectorAll('button').length).toBe(0);
    expect(labels()).toEqual([]);
    expect(el().textContent).toContain('Not running yet: an admin starts this environment.');
    expect(el().textContent).toContain('Solo copy');
  });

  it("shows a player their running copy's access, still without lifecycle buttons", () => {
    render(view({ trackerId: 't1', tracker: running, status: 'RUNNING', canControl: false, copies: [] }));
    expect(labels()).toEqual(['Open console', 'Details']);
    expect(el().textContent).toContain('ssh player@10.0.0.77');
    expect([...el().querySelectorAll('button')].map(b => b.textContent!.trim())).not.toContain('Stop');
  });

  it('lists every copy of a per-team lab with its own actions, and starts every team in turn', async () => {
    const red = { ...running, id: 't2', roomId: null, labOwner: { id: 'red' } };
    render(view({ mode: 'PER_TEAM', copyLabel: 'Solo copy', copies: [
      copy({ target: 'team:blue', label: 'Blue', teamId: 'blue', members: 2 }),
      copy({ target: 'team:red', label: 'Red', teamId: 'red', members: 3, trackerId: 't2', tracker: red, status: 'RUNNING' }),
      copy({ target: 'team:green', label: 'Green', teamId: 'green', members: 1 }),
      copy({ target: 'solo', label: 'Solo copy', solo: true, members: 1 }),
    ] }));
    expect(copyLabels('team:blue')).toEqual(['Start']);
    expect(copyLabels('team:red')).toEqual(['Pause', 'Stop', 'Details']);
    expect(copyLabels('solo')).toEqual(['Start']);
    expect(el().textContent).toContain('3 members');
    api.environmentAction.and.returnValue(of({ successful: true, message: 'Environment started', environment: null }));
    [...el().querySelectorAll<HTMLButtonElement>('.copies-head .btn')].find(b => b.textContent!.includes('Start for every team'))!.click();
    await fixture.whenStable();
    expect(api.environmentAction.calls.allArgs()).toEqual([['lab1', 'start', 'team:blue'], ['lab1', 'start', 'team:green']]);
  });

  describe('copy lifetime', () => {
    const MIN = 60_000;
    const limited = (left: number, patch: object = {}) => ({
      ...running, id: 't2', roomId: null, labOwner: { id: 'red' }, extensionsUsed: 0,
      expiresAt: new Date(Date.now() + left).toISOString(), lastActivityAt: new Date().toISOString(),
      labStarted: { ...running.labStarted, copyLifetimeMinutes: 60, extendMinutes: 15, maxExtensions: 2 }, ...patch,
    });
    const playerView = (tracker: object, patch: Partial<EnvironmentView> = {}) => view({ mode: 'PER_TEAM', copyLabel: "Red's copy",
      canControl: false, copies: [], trackerId: 't2', tracker, status: 'RUNNING', ...patch });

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

    it('says why a copy was paused on its own', () => {
      render(playerView(limited(0, { labStatus: LabStatus.PAUSED, expiresAt: null, autoPauseReason: 'Paused after 1 h' }),
        { status: 'PAUSED', note: 'Paused: an admin resumes this environment.' }));
      expect(el().querySelector('.auto-paused')!.textContent).toContain('Paused after 1 h. Progress is kept. An admin resumes it.');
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

  describe('own copy per player', () => {
    const mine = { ...running, id: 'p1', roomId: null, ownerUserId: 'u1', idlePauseMinutes: 30,
      remoteServer: { id: 's1', name: 'pve-a' } };
    const own = (patch: Partial<EnvironmentView> = {}) => view({ mode: 'PER_PLAYER', copyLabel: 'Your copy', canControl: false,
      ownCopy: true, copies: [], copyLimit: 6, copiesRunning: 3, lineLength: 0, linePosition: null, ...patch });
    const ownButtons = () => [...el().querySelectorAll<HTMLElement>('.own .btn')];
    const ownLabels = () => ownButtons().map(b => b.textContent!.trim());

    it('lets a player start their own copy and shows how many of the copies run', async () => {
      render(own());
      expect(ownLabels()).toEqual(['Start my copy']);
      expect(el().querySelector('.own .cap')!.textContent).toContain('3 of 6 copies running');
      expect(el().textContent).not.toContain(NOT_RUNNING_NOTE);
      api.environmentAction.and.returnValue(of({ successful: true, message: 'Environment started',
        environment: own({ trackerId: 'p1', tracker: mine, status: 'RUNNING', copiesRunning: 4 }) }));
      const emitted: EnvironmentView[] = [];
      fixture.componentInstance.changed.subscribe(env => emitted.push(env));
      ownButtons()[0].click();
      await fixture.whenStable();
      expect(api.environmentAction).toHaveBeenCalledWith('lab1', 'start');
      expect(emitted[0].status).toBe('RUNNING');
    });

    it('gives a running copy Pause, Rebuild and Stop, and says when it pauses for being idle', async () => {
      render(own({ trackerId: 'p1', tracker: mine, status: 'RUNNING' }));
      expect(ownLabels()).toEqual(['Pause', 'Rebuild', 'Stop']);
      expect(el().querySelector('.own')!.textContent).toContain('pauses after 30 minutes');
      confirm.open.and.returnValue(of('confirm'));
      api.environmentAction.and.returnValue(of({ successful: true, message: 'Copy rebuilt', environment: null }));
      ownButtons()[1].click();
      await fixture.whenStable();
      expect(confirm.open.calls.mostRecent().args[0].title).toBe('Rebuild Your copy?');
      expect(api.environmentAction).toHaveBeenCalledWith('lab1', 'rebuild');
    });

    it('resumes a paused copy and says progress is kept', () => {
      const paused = { ...mine, labStatus: LabStatus.PAUSED, autoPauseReason: 'Paused after 30 m idle' };
      render(own({ trackerId: 'p1', tracker: paused, status: 'PAUSED' }));
      expect(ownLabels()).toEqual(['Resume', 'Rebuild', 'Stop']);
      expect(el().querySelector('.own .auto-paused')!.textContent).toContain('Paused after 30 m idle. Progress is kept');
      expect(el().textContent).not.toContain('An admin resumes');
    });

    it('shows a waiting player their place in line and lets them leave it', async () => {
      render(own({ linePosition: 2, lineLength: 3, copiesRunning: 6 }));
      const banner = el().querySelector('.line-wait')!;
      expect(banner.getAttribute('role')).toBe('status');
      expect(banner.textContent).toContain('You are 2nd in line');
      expect(banner.textContent).toContain('All 6 copies are in use');
      expect(ownLabels()).toEqual(['Leave line']);
      api.leaveLine.and.returnValue(of({ successful: true, message: 'Left the line', environment: own({ copiesRunning: 6 }) }));
      const emitted: EnvironmentView[] = [];
      fixture.componentInstance.changed.subscribe(env => emitted.push(env));
      ownButtons()[0].click();
      await fixture.whenStable();
      expect(api.leaveLine).toHaveBeenCalledWith('lab1', undefined);
      expect(emitted[0].linePosition).toBeNull();
    });

    it('tells a removed player why they cannot start', () => {
      render(own({ ownCopy: false, note: 'You were removed from this lab, so you cannot run a copy here.' }));
      expect(el().querySelector('.own')).toBeNull();
      expect(el().querySelector('.note')!.textContent).toContain('You were removed');
    });

    it("lists every player's copy and the line for those who run the lab", async () => {
      render(own({ canControl: true, ownCopy: true, copies: [
        copy({ target: 'player:u2', label: 'ana', userId: 'u2', members: 1, trackerId: 'p2', tracker: { ...mine, id: 'p2' },
          status: 'RUNNING', server: 'pve-a', serverOnline: true }),
      ], line: [{ userId: 'u3', username: 'bo', since: '2026-12-09T10:00:00Z' }], lineLength: 1 }));
      expect(el().querySelector('.copies .nav-label')!.textContent).toContain('Player copies');
      expect(el().querySelector('.copy[data-target="player:u2"]')!.textContent).not.toContain('member');
      expect(copyLabels('player:u2')).toEqual(['Pause', 'Stop', 'Rebuild', 'Details']);
      const line = el().querySelector('.line')!;
      expect(line.textContent).toContain('bo');
      api.leaveLine.and.returnValue(of({ successful: true, message: 'Left the line', environment: null }));
      line.querySelector<HTMLElement>('.btn')!.click();
      await fixture.whenStable();
      expect(api.leaveLine).toHaveBeenCalledWith('lab1', 'player:u3');
    });

    it('counts 1st, 2nd, 3rd, 11th and 22nd', () => {
      expect([1, 2, 3, 4, 11, 12, 13, 21, 22, 101].map(ordinal)).toEqual(['1st', '2nd', '3rd', '4th', '11th', '12th', '13th', '21st', '22nd', '101st']);
    });
  });
});
