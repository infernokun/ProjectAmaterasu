import { LabStatus } from '../../../enums/lab-status.enum';
import { LabType } from '../../../enums/lab-type.enum';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { Lab } from '../../../models/lab/lab.model';
import { RemoteServer } from '../../../models/lab/remote-server.model';
import {
  bastionOf, bastionPort, bestServer, labActions, labDetail, lifeStep, loginUser, mayOpenConsole, plainTypeLabel, serviceName, vmLook,
} from './lab-view';

describe('lab view rules', () => {
  const compose = (status: LabStatus, services: object[] = []) => new LabTracker({
    id: 'lt1', labStatus: status, services, labStarted: { labType: LabType.DOCKER_COMPOSE, name: 'Log Hunting' },
  });

  it('offers Pause and Stop while running, Resume when paused, a fresh copy when stopped', () => {
    expect(labActions(compose(LabStatus.ACTIVE), LabStatus.ACTIVE)).toEqual(jasmine.objectContaining({ canPause: true, canStop: true, canResume: false, canRemove: false }));
    expect(labActions(compose(LabStatus.PAUSED), LabStatus.PAUSED)).toEqual(jasmine.objectContaining({ canResume: true, canStop: true, canRemove: true, canPause: false }));
    expect(labActions(compose(LabStatus.STOPPED), LabStatus.STOPPED)).toEqual(jasmine.objectContaining({ canStartFresh: true, canRemove: true, canStop: false }));
  });

  it('offers nothing but a working note while a request runs', () => {
    const can = labActions(compose(LabStatus.ACTIVE), 'PAUSING');
    expect(can.working).toBeTrue();
    expect(can.canPause || can.canStop || can.canResume || can.canOpen).toBeFalse();
  });

  it('offers a restart for the service that went down', () => {
    const tracker = compose(LabStatus.DEGRADED, [
      { name: 'lt1-web-1', service: 'web', state: 'running' },
      { name: 'lt1-kibana-1', state: 'exited' },
    ]);
    expect(labActions(tracker, LabStatus.DEGRADED).canRestart).toBeTrue();
    expect(serviceName(tracker, tracker.services![1])).toBe('kibana');
    expect(labDetail(tracker, LabStatus.DEGRADED)).toBe('1 of 2 services running. kibana is not running.');
  });

  it('counts a mixed copy\'s VMs and services together, and restarts its services', () => {
    const tracker = new LabTracker({
      id: 'lt2', labStatus: LabStatus.DEGRADED, labStarted: { labType: LabType.MIXED, name: 'Grid' },
      vms: [{ vmid: 101, name: 'router', status: 'running' }],
      services: [{ name: 'lt2-hmi-1', service: 'hmi', state: 'running' }, { name: 'lt2-plc-1', service: 'plc', state: 'exited' }],
    } as never);
    expect(labDetail(tracker, LabStatus.DEGRADED)).toBe('2 of 3 VMs and services running. plc is not running.');
    expect(labActions(tracker, LabStatus.DEGRADED).canRestart).toBeTrue();
  });

  it('tells players the state without servers, copies or services', () => {
    const vmLab = (status: LabStatus) => new LabTracker({
      id: 'lt5', labStatus: status, labStarted: { labType: LabType.VIRTUAL_MACHINE, name: 'Pivot' }, remoteServer: { name: 'pve-a' },
      vms: [{ vmid: 101, name: 'target', status: 'running' }],
    });
    const degraded = compose(LabStatus.DEGRADED, [{ name: 'lt1-web-1', state: 'running' }, { name: 'lt1-kibana-1', state: 'exited' }]);
    expect(labDetail(vmLab(LabStatus.ACTIVE), LabStatus.ACTIVE, false)).toBe('1 of 1 VMs running. Use the console to get in.');
    expect(labDetail(degraded, LabStatus.DEGRADED, false)).toBe('Some parts of this lab are not running.');
    expect(labDetail(vmLab(LabStatus.PAUSED), LabStatus.PAUSED, false)).toBe('Paused. Your progress is kept.');
    expect(labDetail(vmLab(LabStatus.STOPPED), LabStatus.STOPPED, false)).toBe('Not running right now.');
    expect(labDetail(vmLab(LabStatus.FAILED), LabStatus.FAILED, false)).toBe("Your lab couldn't start. Your instructor can start it again.");
    expect(labDetail(vmLab(LabStatus.ACTIVE), 'STARTING', false)).toBe('Getting your lab ready. This usually takes under a minute.');
    expect(labDetail(vmLab(LabStatus.ACTIVE), 'STARTING')).toBe('Working on pve-a. This usually takes under a minute.');
    expect(labDetail(vmLab(LabStatus.FAILED), LabStatus.FAILED)).toContain('pve-a');
    expect(plainTypeLabel(new Lab({ labType: LabType.VIRTUAL_MACHINE }))).toBe('Virtual machines');
    expect(plainTypeLabel(new Lab({ labType: LabType.DOCKER_COMPOSE }))).toBe('Containers');
  });

  it('keeps VM consoles on a shared copy to staff unless the environment lets players open them', () => {
    const shared = (open?: boolean) => new LabTracker({
      id: 'lt6', labStatus: LabStatus.ACTIVE, roomId: 'r1', remoteServer: { name: 'pve-a' },
      labStarted: { labType: LabType.VIRTUAL_MACHINE, name: 'Pivot', sharedConsolesForPlayers: open },
      vms: [{ vmid: 101, name: 'target', status: 'running' }],
    });
    expect(mayOpenConsole(shared(), false)).toBeFalse();
    expect(mayOpenConsole(shared(), true)).toBeTrue();
    expect(mayOpenConsole(shared(true), false)).toBeTrue();
    expect(mayOpenConsole(new LabTracker({ id: 'lt7', labStarted: { labType: LabType.VIRTUAL_MACHINE } }), false)).toBeTrue();
    expect(labDetail(shared(), LabStatus.ACTIVE, false)).toBe('1 of 1 VMs running. Connect with your own login.');
    expect(labDetail(shared(true), LabStatus.ACTIVE, false)).toBe('1 of 1 VMs running. Use the console to get in.');
  });

  it('places the lifecycle step', () => {
    expect(lifeStep('RESUMING')).toBe('run');
    expect(lifeStep(LabStatus.PAUSED)).toBe('pause');
    expect(lifeStep('STOPPING')).toBe('stop');
    expect(lifeStep(LabStatus.FAILED)).toBeNull();
  });

  it('starts on the online server with the most free memory', () => {
    const server = (name: string, status: LabStatus, availableRam: number) =>
      new RemoteServer({ id: name, name, remoteServerStats: { status, availableRam } });
    expect(bestServer([server('a', LabStatus.ACTIVE, 2), server('b', LabStatus.OFFLINE, 64), server('c', LabStatus.ACTIVE, 8)])?.name).toBe('c');
    expect(bestServer([server('b', LabStatus.OFFLINE, 64)])).toBeUndefined();
    const closed = new RemoteServer({ id: 'd', name: 'd', noNewLabs: true, remoteServerStats: { status: LabStatus.ACTIVE, availableRam: 128 } });
    expect(bestServer([closed, server('a', LabStatus.ACTIVE, 2)])?.name).toBe('a');
  });

  it('calls a running VM Starting up until its guest agent answers', () => {
    expect(vmLook({ status: 'running', guestAgent: true, ready: false })).toEqual({ tone: 'work', label: 'Starting up' });
    expect(vmLook({ status: 'running', guestAgent: true, ready: true })).toEqual({ tone: 'active', label: 'Ready' });
    expect(vmLook({ status: 'running' })).toEqual({ tone: 'active', label: 'running' });
    expect(vmLook({ status: 'stopped', guestAgent: true, ready: false })).toEqual({ tone: 'off', label: 'stopped' });
  });

  it('finds the bastion and the login user', () => {
    const lab = new LabTracker({ id: 'lt1', vms: [{ vmid: 1, ciuser: 'debian' }, { vmid: 2, name: 'tpl-bastion', role: 'bastion', ciuser: 'player' }] });
    expect(bastionOf(lab)?.name).toBe('tpl-bastion');
    expect(loginUser(lab)).toBe('player');
    expect(loginUser(new LabTracker({ id: 'lt2', vms: [{ vmid: 1 }, { vmid: 3, ciuser: 'debian' }] }))).toBe('debian');
    expect(bastionOf(new LabTracker({ id: 'lt3', vms: [{ vmid: 1 }] }))).toBeNull();
  });

  it('takes a Docker copy\'s published bastion like a bastion VM', () => {
    const copy = new LabTracker({ id: 'lt4', labStarted: { labType: LabType.DOCKER_COMPOSE }, labStatus: LabStatus.ACTIVE,
      services: [{ name: 'lt4-bastion-1', service: 'bastion', state: 'running' }],
      dockerBastion: { name: 'bastion', accessAddress: '192.168.20.11', accessPort: 22004, labSubnet: '10.200.3.0/24', username: 'analyst' } });
    expect(bastionOf(copy)).toEqual({ name: 'bastion', accessAddress: '192.168.20.11', accessPort: 22004, labSubnet: '10.200.3.0/24',
      user: 'analyst' });
    expect(loginUser(copy)).toBe('analyst');
    expect(bastionPort(copy)).toBe(22004);
    expect(labDetail(copy, LabStatus.ACTIVE)).toBe('1 of 1 services running. SSH in through the bastion or open its terminal.');
  });
});
