import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { NEVER, Subject, of } from 'rxjs';
import { AuditService } from '../../../core/services/audit.service';
import { LabTrackersStore } from '../../../core/stores/lab-trackers.store';
import { LabStatus } from '../../../enums/lab-status.enum';
import { LabType } from '../../../enums/lab-type.enum';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { WebsocketService } from '../../../services/websocket.service';
import { PlayApiService } from '../data/play-api.service';
import { RoomPlayStore } from '../rooms/room-play.store';
import { SessionStore } from '../../../core/stores/session.store';
import { ServerType } from '../../../enums/server-type.enum';
import { ConsoleService } from './console.service';
import { LabConsolePage } from './lab-console.page';
import { XTERM_LOADER } from './terminal';

describe('LabConsolePage VMs', () => {
  let fixture: ComponentFixture<LabConsolePage>;
  let state: string;

  const bastion = (address: string | null, ready: boolean) => ({
    vmid: 105, name: 'red-fox-pivot-tpl-bastion', status: 'running', role: 'bastion', ciuser: 'player', guestAgent: true,
    ready, accessAddress: address, uplinkBridge: 'vmbr0', labSubnet: '172.16.0.0/24', cpus: 1, maxmem: 536870912,
  });
  const tracker = (vms: object[]) => new LabTracker({
    id: 'lt1', labStatus: LabStatus.ACTIVE, labStarted: { id: 'lab1', name: 'Pivot', labType: LabType.VIRTUAL_MACHINE },
    remoteServer: { name: 'pve-a' }, bridges: ['abr0'], vms,
  });

  /** Inside a lab when `own` is given: the viewer's own copy there. Staff unless `runner` is false. */
  function render(current: LabTracker, own?: string | null, runner = true) {
    TestBed.configureTestingModule({
      imports: [LabConsolePage],
      providers: [
        provideRouter([]),
        { provide: WebsocketService, useValue: { getMessage: () => new Subject().asObservable() } },
        { provide: SessionStore, useValue: { canRun: () => runner, isAdmin: () => false } },
        { provide: LabTrackersStore, useValue: { byId: () => new Map([['lt1', current]]), displayState: () => () => state } },
        { provide: PlayApiService, useValue: { tracker: () => of(current), challengesForLab: () => of([]), access: () => of({}) } },
        { provide: AuditService, useValue: { list: () => of({ content: [] }) } },
        ...(own !== undefined ? [{ provide: RoomPlayStore, useValue: { roomId: () => 'r1', overview: () => ({ environment: { trackerId: own } }) } }] : []),
      ],
    });
    fixture = TestBed.createComponent(LabConsolePage);
    if (own === undefined) fixture.componentRef.setInput('trackerId', 'lt1');
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const badges = () => Array.from(el().querySelectorAll('app-status-badge')).map(badge => badge.textContent?.trim());

  beforeEach(() => (state = LabStatus.ACTIVE));

  it('shows SSH access through the bastion and the uplink in the bridge note', () => {
    render(tracker([bastion('10.0.0.42', true), { vmid: 106, name: 'red-fox-pivot-tpl-target', status: 'running', guestAgent: true, ready: true }]));
    expect(el().textContent).toContain('SSH access');
    expect(el().textContent).toContain('ssh player@10.0.0.42');
    expect(el().textContent).toContain('Bastion');
    expect(el().textContent).toContain('The bastion red-fox-pivot-tpl-bastion is the one way in');
    expect(el().textContent).toContain('vmbr0');
  });

  it('says Starting up until the guest agent answers, then Ready', () => {
    render(tracker([bastion(null, false), { vmid: 106, name: 'red-fox-pivot-tpl-target', status: 'running', guestAgent: true, ready: true },
      { vmid: 107, name: 'cirros', status: 'running' }]));
    expect(badges()).toContain('Starting up');
    expect(badges()).toContain('Ready');
    expect(badges()).toContain('running');
    expect(el().textContent).toContain("Waiting for the bastion's address");
  });

  it('hides access while the lab is paused', () => {
    state = LabStatus.PAUSED;
    render(tracker([{ ...bastion('10.0.0.42', false), status: 'stopped' }]));
    expect(el().textContent).not.toContain('SSH access');
    expect(badges()).toContain('stopped');
  });

  it('keeps the plain bridge note without a bastion', () => {
    render(tracker([{ vmid: 106, name: 'target', status: 'running' }]));
    expect(el().textContent).toContain('cannot reach other teams or the Proxmox node');
    expect(el().textContent).not.toContain('one way in');
    expect(el().textContent).not.toContain('SSH access');
  });

  it('shows staff the server, VMIDs and meters', () => {
    render(tracker([bastion('10.0.0.42', true)]));
    expect(el().textContent).toContain('Proxmox VM');
    expect(el().textContent).toContain('pve-a');
    expect(el().textContent).toContain('VMID');
    expect(el().textContent).toContain('vCPU');
  });

  describe('for a player', () => {
    it('hides the server, ids, meters and bridges', () => {
      render(tracker([bastion('10.0.0.42', true), { vmid: 106, name: 'target', status: 'running' }]), undefined, false);
      const text = el().textContent!;
      expect(text).toContain('Virtual machines');
      expect(text).toContain('ssh player@10.0.0.42');
      expect(text).toContain("Reach the lab's machines through the bastion.");
      for (const hidden of ['pve-a', 'Proxmox', 'VMID', 'vCPU', 'Memory', 'vmbr0', 'abr0', 'Version', 'Server', 'lab id']) {
        expect(text).withContext(hidden).not.toContain(hidden);
      }
    });

    it('offers no console on a shared copy unless the environment lets players open it', () => {
      const shared = (open: boolean) => new LabTracker({ ...tracker([{ vmid: 106, name: 'target', status: 'running' }]), roomId: 'r1',
        labStarted: { id: 'lab1', name: 'Pivot', labType: LabType.VIRTUAL_MACHINE, sharedConsolesForPlayers: open } });
      const openButtons = () => Array.from(el().querySelectorAll('.btn')).filter(b => b.textContent?.includes('Open console'));
      render(shared(false), undefined, false);
      expect(openButtons().length).toBe(0);
      expect(el().querySelector('.staff-console')!.textContent).toContain('their consoles are for staff');

      TestBed.resetTestingModule();
      render(shared(true), undefined, false);
      expect(openButtons().length).toBe(1);
      expect(el().querySelector('.staff-console')).toBeNull();

      TestBed.resetTestingModule();
      render(shared(false));
      expect(openButtons().length).toBe(1);
    });

    it('says a paused lab keeps progress', () => {
      state = LabStatus.PAUSED;
      render(tracker([{ ...bastion('10.0.0.42', false), status: 'stopped' }]), undefined, false);
      expect(el().textContent).toContain('This lab is paused. Your progress is kept.');
      expect(el().textContent).not.toContain('Resume');
    });

    it('says a failed lab is for the instructor', () => {
      state = LabStatus.FAILED;
      render(tracker([]), undefined, false);
      expect(el().textContent).toContain("Your lab couldn't start. Your instructor can start it again.");
      expect(el().textContent).not.toContain('Check the logs');
    });
  });

  describe('inside a lab', () => {
    it('shows the viewer\'s own copy with consoles under the lab and no All labs link', () => {
      render(tracker([bastion('10.0.0.42', true)]), 'lt1');
      expect(el().textContent).toContain('Pivot');
      const open = Array.from(el().querySelectorAll<HTMLAnchorElement>('a.btn')).find(a => a.textContent?.includes('Open console'))!;
      expect(open.getAttribute('href')).toBe('/labs/r1/console/105?copy=lt1');
      expect(el().textContent).not.toContain('All labs');
    });

    it('shows the copy in ?copy= over the viewer\'s own', () => {
      render(tracker([bastion('10.0.0.42', true)]), 'mine');
      fixture.componentRef.setInput('copy', 'lt1');
      fixture.detectChanges();
      expect(el().textContent).toContain('Pivot');
    });

    it('says there is no copy yet when the viewer has none', () => {
      render(tracker([]), null);
      expect(el().textContent).toContain('No copy to show yet');
    });
  });
});

describe('LabConsolePage Docker bastion and terminals', () => {
  let fixture: ComponentFixture<LabConsolePage>;
  let consoles: jasmine.SpyObj<ConsoleService>;

  const copy = (server: object, bastion: object | null = { name: 'bastion', accessAddress: '192.168.20.11', accessPort: 22004,
    labSubnet: '10.200.3.0/24', username: 'player' }) => new LabTracker({
    id: 'lt1', labStatus: LabStatus.ACTIVE, labStarted: { id: 'lab1', name: 'Pivot (Docker)', labType: LabType.DOCKER_COMPOSE },
    remoteServer: server, dockerBastion: bastion,
    services: [{ name: 'lt1-bastion-1', service: 'bastion', state: 'running' }, { name: 'lt1-jump-1', service: 'jump', state: 'running' }],
  });
  const agentHost = { name: 'lab-1', serverType: ServerType.DOCKER_HOST, dockerConnection: 'AGENT' };

  function render(current: LabTracker, runner: boolean) {
    consoles = jasmine.createSpyObj<ConsoleService>('ConsoleService', ['openTerminal', 'connectTerminal']);
    consoles.openTerminal.and.returnValue(NEVER);
    TestBed.configureTestingModule({
      imports: [LabConsolePage],
      providers: [
        provideRouter([]),
        { provide: WebsocketService, useValue: { getMessage: () => new Subject().asObservable() } },
        { provide: LabTrackersStore, useValue: { byId: () => new Map([['lt1', current]]), displayState: () => () => LabStatus.ACTIVE } },
        { provide: PlayApiService, useValue: { tracker: () => of(current), challengesForLab: () => of([]), access: () => of({}) } },
        { provide: AuditService, useValue: { list: () => of({ content: [] }) } },
        { provide: SessionStore, useValue: { canRun: () => runner, isAdmin: () => runner } },
        { provide: ConsoleService, useValue: consoles },
        { provide: XTERM_LOADER, useValue: () => new Promise(() => undefined) },
      ],
    });
    fixture = TestBed.createComponent(LabConsolePage);
    fixture.componentRef.setInput('trackerId', 'lt1');
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const buttons = (label: string) => Array.from(el().querySelectorAll('button:not([role="tab"])')).filter(b => b.textContent?.trim() === label) as HTMLElement[];
  const tab = (label: string) => Array.from(el().querySelectorAll('[role="tab"]')).find(b => b.textContent?.trim() === label) as HTMLElement | undefined;

  it('shows the bastion\'s SSH access with its published port', () => {
    render(copy(agentHost), false);
    expect(el().textContent).toContain('SSH access');
    expect(el().textContent).toContain('ssh -p 22004 player@192.168.20.11');
  });

  it('gives players a terminal on the bastion only', () => {
    render(copy(agentHost), false);
    expect(buttons('Terminal').length).toBe(1);
    buttons('Terminal')[0].click();
    fixture.detectChanges();
    expect(tab('Terminal')!.getAttribute('aria-selected')).toBe('true');
    expect(consoles.openTerminal).toHaveBeenCalledWith('lt1', 'bastion');
    expect(el().querySelector('[aria-label="Services to open a terminal in"]')).toBeNull();
  });

  it('keeps the terminal open across a tab switch', () => {
    render(copy(agentHost), false);
    buttons('Terminal')[0].click();
    fixture.detectChanges();
    (el().querySelector('[role="tab"]') as HTMLElement).click();
    fixture.detectChanges();
    expect(el().querySelector('app-service-terminal')!.closest('[hidden]')).not.toBeNull();
    tab('Terminal')!.click();
    fixture.detectChanges();
    expect(el().querySelector('app-service-terminal')!.closest('[hidden]')).toBeNull();
    expect(consoles.openTerminal).toHaveBeenCalledTimes(1);
  });

  it('lets those who run the lab pick any running service', () => {
    render(copy(agentHost), true);
    expect(buttons('Terminal').length).toBe(2);
    buttons('Terminal')[1].click();
    fixture.detectChanges();
    expect(consoles.openTerminal).toHaveBeenCalledWith('lt1', 'jump');
    const picks = el().querySelector('[aria-label="Services to open a terminal in"]')!;
    expect(picks.textContent).toContain('bastion');
    expect(picks.textContent).toContain('jump');
  });

  it('hides images and networks from players', () => {
    const current = copy(agentHost);
    current.services = current.services!.map(service => ({ ...service, image: 'shop/app:1.2', networks: ['lt1_lab'] }));
    render(current, false);
    expect(el().textContent).toContain('Containers');
    expect(el().textContent).not.toContain('shop/app:1.2');
    expect(el().textContent).not.toContain('lt1_lab');
    expect(el().textContent).not.toContain('lab-1');
    expect(Array.from(el().querySelectorAll('th')).map(th => th.textContent?.trim())).not.toContain('Network');
  });

  it('shows staff the image, network and server', () => {
    const current = copy(agentHost);
    current.services = current.services!.map(service => ({ ...service, image: 'shop/app:1.2', networks: ['lt1_lab'] }));
    render(current, true);
    expect(el().textContent).toContain('shop/app:1.2');
    expect(el().textContent).toContain('lt1_lab');
    expect(el().textContent).toContain('lab-1');
  });

  it('has no terminal on an SSH host', () => {
    render(copy({ ...agentHost, dockerConnection: 'SSH' }), true);
    expect(tab('Terminal')).toBeUndefined();
    expect(buttons('Terminal').length).toBe(0);
  });
});

describe('LabConsolePage live updates', () => {
  let fixture: ComponentFixture<LabConsolePage>;
  let messages: Subject<unknown>;

  const copy = (status: LabStatus, name = 'Pivot') => ({
    id: 'lt9', labStatus: status, labStarted: { id: 'lab1', name, labType: LabType.VIRTUAL_MACHINE }, ownerUserId: 'u1', vms: [],
  });

  function render(lab?: object) {
    messages = new Subject();
    TestBed.configureTestingModule({
      imports: [LabConsolePage],
      providers: [
        provideRouter([]),
        { provide: WebsocketService, useValue: { getMessage: () => messages.asObservable() } },
        { provide: SessionStore, useValue: { canRun: () => false, isAdmin: () => false } },
        { provide: LabTrackersStore, useValue: { byId: () => new Map(), displayState: () => (t: LabTracker) => t.labStatus } },
        { provide: PlayApiService, useValue: { tracker: () => of(new LabTracker(copy(LabStatus.ACTIVE))), challengesForLab: () => of([]), access: () => of({}) } },
        { provide: AuditService, useValue: { list: () => of({ content: [] }) } },
        ...(lab ? [{ provide: RoomPlayStore, useValue: lab }] : []),
      ],
    });
    fixture = TestBed.createComponent(LabConsolePage);
    if (!lab) fixture.componentRef.setInput('trackerId', 'lt9');
    fixture.detectChanges();
  }

  const text = () => (fixture.nativeElement as HTMLElement).textContent ?? '';

  it('keeps a copy it fetched on its own up to date', async () => {
    render();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(text()).toContain('Active');
    messages.next({ type: 'labTracker', action: 'updated', labTracker: copy(LabStatus.PAUSED) });
    fixture.detectChanges();
    expect(text()).toContain('Paused');
    messages.next({ type: 'labTracker', action: 'updated', labTracker: { ...copy(LabStatus.ACTIVE), id: 'other' } });
    fixture.detectChanges();
    expect(text()).toContain('Paused');
  });

  it("inside a lab, shows the lab's live copy of the viewer's environment", () => {
    render({ roomId: () => 'r1', overview: () => ({ environment: { trackerId: 'lt9', tracker: copy(LabStatus.ACTIVE, 'Pivot live') } }) });
    expect(text()).toContain('Pivot live');
  });
});
