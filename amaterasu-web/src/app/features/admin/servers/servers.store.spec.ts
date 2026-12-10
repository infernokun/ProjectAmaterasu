import { TestBed } from '@angular/core/testing';
import { of, throwError } from 'rxjs';
import { LabStatus } from '../../../enums/lab-status.enum';
import { ServerType } from '../../../enums/server-type.enum';
import { agentLine, imageSize, osLine, sentence, serverHealth, serverKindLabel, uptime, usage } from './server-health';
import { Server, ServerStats, ServersService, toCheck, toServer } from './servers.service';
import { ServersStore } from './servers.store';

const stats = (patch: Partial<ServerStats> = {}): ServerStats => ({
  status: LabStatus.ACTIVE, totalRam: 64, usedRam: 38, availableRam: 26, cpu: 16, cpuUsagePercent: 42,
  totalDiskSpace: 1000, usedDiskSpace: 410, availableDiskSpace: 590, uptime: 12 * 86400, updatedAt: '2026-11-04 12:00:00', ...patch,
});

const server = (id: string, patch: Partial<Server> = {}): Server => ({
  id, name: id, ipAddress: '10.20.0.11', port: 22, serverType: ServerType.DOCKER_HOST, noNewLabs: false, dockerConnection: 'SSH', stats: stats(), ...patch,
});

describe('serverHealth', () => {
  it('reads online, busy, offline and unchecked servers', () => {
    const online = serverHealth(server('dock-01'));
    expect(online.label).toBe('Online');
    expect(online.cpu.text).toBe('42% of 16');
    expect(online.memory).toEqual({ label: 'Memory', pct: 59, level: 'ok', text: '38 of 64 GB' });
    expect(online.disk.text).toBe('0.4 of 1 TB');

    const busy = serverHealth(server('dock-02', { stats: stats({ cpuUsagePercent: 88 }) }));
    expect(busy.label).toBe('Busy');
    expect(busy.cpu.level).toBe('bad');

    expect(serverHealth(server('pve-b', { stats: stats({ status: LabStatus.OFFLINE }) })).label).toBe('Offline');
    expect(serverHealth(server('new', { stats: null })).label).toBe('Not checked');

    const unread = serverHealth(server('pve-a', { serverType: ServerType.PROXMOX, stats: stats({ totalRam: 0, cpu: 0, cpuUsagePercent: 0 }) }));
    expect(unread.label).toBe('Online');
    expect(unread.memory.text).toBe('no data');
  });

  it('shows a Proxmox node\'s meters and uptime from its node status', () => {
    // What the REST side stores for the PVE 9.2.2 node proxmox2
    const pve = server('pve-a', {
      serverType: ServerType.PROXMOX, port: 8006, nodeName: 'proxmox2',
      stats: stats({
        hostname: 'proxmox2', osName: 'Proxmox VE', osVersion: '9.2.2', cpu: 4, cpuUsagePercent: 0.2,
        totalRam: 31.2, usedRam: 1.7, availableRam: 29.5, totalDiskSpace: 64.1, usedDiskSpace: 4.1, availableDiskSpace: 56.6,
        uptime: 16532,
      }),
    });
    const health = serverHealth(pve);
    expect(health.label).toBe('Online');
    expect(health.cpu).toEqual({ label: 'CPU', pct: 0, level: 'ok', text: '0% of 4' });
    expect(health.memory).toEqual({ label: 'Memory', pct: 5, level: 'ok', text: '2 of 31 GB' });
    expect(health.disk).toEqual({ label: 'Disk', pct: 6, level: 'ok', text: '4 of 64 GB' });
    expect(osLine(pve)).toBe('Proxmox VE 9.2.2 · up 4 h');

    const offline = server('pve-a', { serverType: ServerType.PROXMOX, stats: stats({ status: LabStatus.OFFLINE, osName: 'Proxmox VE', osVersion: '9.2.2' }) });
    expect(osLine(offline)).toBe('Proxmox VE 9.2.2');
    expect(serverHealth(offline).memory.text).toBe('no data');
  });

  it('carries the reason or warning of the last check', () => {
    const raw = { id: 'p1', name: 'pve-a', serverType: ServerType.PROXMOX,
      remoteServerStats: { status: LabStatus.ACTIVE, totalRam: 31.2, warning: "Can list VMs but can't deploy labs: missing VM.Clone on /vms" } };
    expect(toServer(raw).stats?.warning).toBe("Can list VMs but can't deploy labs: missing VM.Clone on /vms");
    expect(sentence('No node called pve9 on that host')).toBe('No node called pve9 on that host.');
    expect(sentence('Done.')).toBe('Done.');
  });

  it('reads connection tests from this API and from older ones', () => {
    expect(toCheck(true)).toEqual({ connected: true });
    expect(toCheck({ connected: false, reason: 'Proxmox rejected the token. Use the full USER@REALM!TOKENID=SECRET' }))
      .toEqual({ connected: false, reason: 'Proxmox rejected the token. Use the full USER@REALM!TOKENID=SECRET', warning: null });
  });

  it('reads an agent host and what its agent reported', () => {
    const raw = { id: 'a1', name: 'lab-1', serverType: ServerType.DOCKER_HOST, dockerConnection: 'AGENT', port: 8443,
      remoteServerStats: { status: LabStatus.ACTIVE, totalRam: 31.2, agentVersion: '0.1.0', dockerVersion: '29.9.2',
        composeVersion: '5.7.1', tlsFingerprint: 'AB:CD' } };
    const agent = toServer(raw);
    expect(agent.dockerConnection).toBe('AGENT');
    expect(serverKindLabel(agent)).toBe('Docker host · agent');
    expect(agentLine(agent)).toBe('Agent 0.1.0 · Docker 29.9.2 · Compose 5.7.1');
    expect(agent.stats?.tlsFingerprint).toBe('AB:CD');
    const ssh = toServer({ id: 'd1', name: 'dock-01', serverType: ServerType.DOCKER_HOST });
    expect(ssh.dockerConnection).toBe('SSH');
    expect(serverKindLabel(ssh)).toBe('Docker host · SSH');
    expect(agentLine(ssh)).toBe('');
    expect(toServer({ id: 'p1', name: 'pve', serverType: ServerType.PROXMOX }).dockerConnection).toBeNull();
    expect(imageSize(52_300_000)).toBe('52 MB');
    expect(imageSize(1_234_000_000)).toBe('1.2 GB');
    expect(imageSize(null)).toBe('');
  });

  it('reads a Security Onion node and what its agent reported', () => {
    const raw = { id: 'so1', name: 'so-main', serverType: ServerType.SECURITY_ONION, port: 9443, dockerConnection: 'AGENT',
      remoteServerStats: { status: LabStatus.ACTIVE, totalRam: 30.9, cpu: 8, uptime: 3 * 86400, osName: 'Security Onion',
        osVersion: '3.4.0', agentVersion: '0.1.0', tlsFingerprint: 'AB:CD' } };
    const so = toServer(raw);
    expect(so.dockerConnection).toBeNull();
    expect(serverKindLabel(so)).toBe('Security Onion');
    expect(agentLine(so)).toBe('Agent 0.1.0 · Security Onion 3.4.0');
    expect(osLine(so)).toBe('Security Onion 3.4.0 · up 3 days');
    expect(osLine(toServer({ ...raw, remoteServerStats: null }))).toBe('Security Onion');
  });

  it('formats sizes and uptime', () => {
    expect(usage(1100, 4000)).toBe('1.1 of 4 TB');
    expect(usage(29.4, 32)).toBe('29 of 32 GB');
    expect(uptime(41 * 86400)).toBe('41 days');
    expect(uptime(7200)).toBe('2 h');
    expect(uptime(0)).toBe('unknown');
  });
});

describe('ServersStore', () => {
  let api: jasmine.SpyObj<ServersService>;

  beforeEach(() => {
    api = jasmine.createSpyObj<ServersService>('ServersService', ['servers', 'deployments', 'validate', 'add', 'check', 'delete', 'images',
      'settings', 'validateEdit', 'update', 'moveLab', 'setNewLabs', 'availability']);
    api.servers.and.returnValue(of([server('dock-02'), server('dock-01')]));
    api.deployments.and.returnValue(of([
      { id: 'a', labName: 'Web', labType: null, teamId: 't1', teamName: 'Red Fox', status: LabStatus.ACTIVE, serverId: 'dock-01', units: '4 containers', updatedAt: null },
      { id: 'b', labName: 'Web', labType: null, teamId: 't2', teamName: 'Night Owls', status: LabStatus.STOPPED, serverId: 'dock-01', units: '', updatedAt: null },
      { id: 'c', labName: 'Logs', labType: null, teamId: 't2', teamName: 'Night Owls', status: LabStatus.PAUSED, serverId: 'dock-02', units: '', updatedAt: null },
    ]));
    TestBed.configureTestingModule({ providers: [ServersStore, { provide: ServersService, useValue: api }] });
  });

  it('lists the images on a Docker host, and says why when it cannot', async () => {
    api.images.and.returnValue(of([{ id: 'sha256:1', repoTags: ['nginx:1.27'], size: 52_300_000, created: null }]));
    const store = TestBed.inject(ServersStore);
    await store.loadImages('dock-01');
    expect(store.imagesFor()).toBe('dock-01');
    expect(store.images()?.map(image => image.repoTags[0])).toEqual(['nginx:1.27']);

    api.images.and.returnValue(throwError(() => new Error('Nothing answered at https://10.20.0.11:8443')));
    await store.loadImages('dock-02');
    expect(store.images()).toBeNull();
    expect(store.imagesError()).toBeTruthy();
  });

  it('lists servers by name with the labs still deployed on each', () => {
    const store = TestBed.inject(ServersStore);
    store.load();
    expect(store.cards().map(c => c.server.name)).toEqual(['dock-01', 'dock-02']);
    expect(store.cards()[0].deployments.map(d => d.id)).toEqual(['a']);
    expect(store.selected()?.server.id).toBe('dock-01');
    store.select('dock-02');
    expect(store.selected()?.deployments.map(d => d.id)).toEqual(['c']);
  });

  it('leaves Security Onion nodes out of what runs where', () => {
    api.servers.and.returnValue(of([server('dock-01'), server('so-main', { serverType: ServerType.SECURITY_ONION, dockerConnection: null })]));
    const env = { labId: 'l1', labName: 'Web', labType: 'DOCKER_COMPOSE', published: true, templates: [], missing: [], note: null };
    api.availability.and.returnValue(of([
      { serverId: 'dock-01', serverName: 'dock-01', serverType: 'DOCKER_HOST', online: true, noNewLabs: false, problem: null,
        environments: [{ ...env, fit: 'READY' as const }] },
      { serverId: 'so-main', serverName: 'so-main', serverType: 'SECURITY_ONION', online: true, noNewLabs: false, problem: null,
        environments: [{ ...env, fit: 'WRONG_TYPE' as const }] },
    ]));
    const store = TestBed.inject(ServersStore);
    store.load();
    store.loadAvailability();
    expect(store.matrixServers().map(entry => entry.serverId)).toEqual(['dock-01']);
    expect(store.matrix()[0].cells.map(cell => cell.serverId)).toEqual(['dock-01']);
    expect(store.cards().find(card => card.server.id === 'so-main')?.availability).toBeNull();
  });

  it('checks and removes servers', async () => {
    const store = TestBed.inject(ServersStore);
    store.load();
    api.check.and.returnValue(of(server('dock-01', { stats: stats({ status: LabStatus.OFFLINE }) })));
    await store.check('dock-01');
    expect(store.cards()[0].health.label).toBe('Offline');
    expect(store.checking()).toBeNull();

    api.delete.and.returnValue(of({}));
    store.select('dock-02');
    await store.remove('dock-02');
    expect(store.servers().map(s => s.id)).toEqual(['dock-01']);
    expect(store.selected()?.server.id).toBe('dock-01');
  });

  it('lists every team lab that starts on a server, deployed ones first', () => {
    const store = TestBed.inject(ServersStore);
    store.load();
    expect(store.cards()[0].labs.map(d => d.id)).toEqual(['a', 'b']);
    expect(store.cards()[0].deployments.map(d => d.id)).toEqual(['a']);
  });

  it('stops and allows new labs on a server', async () => {
    const store = TestBed.inject(ServersStore);
    store.load();
    api.setNewLabs.and.returnValue(of(server('dock-01', { noNewLabs: true })));
    await store.setNewLabs('dock-01', false);
    expect(api.setNewLabs).toHaveBeenCalledWith('dock-01', false);
    expect(store.cards()[0].server.noNewLabs).toBeTrue();
    expect(store.cards()[0].deployments.map(d => d.id)).toEqual(['a']);
  });

  it('saves server edits into the list', async () => {
    const store = TestBed.inject(ServersStore);
    store.load();
    api.update.and.returnValue(of(server('dock-01', { name: 'dock-01b', port: 2222 })));
    await store.update('dock-01', { name: 'dock-01b', ipAddress: '10.20.0.11', port: 2222, username: 'labs' });
    expect(api.update).toHaveBeenCalledWith('dock-01', jasmine.objectContaining({ port: 2222 }));
    expect(store.servers().find(s => s.id === 'dock-01')?.name).toBe('dock-01b');
  });

  it('moves a lab and reloads the deployments when the move fails', async () => {
    const store = TestBed.inject(ServersStore);
    store.load();
    api.moveLab.and.returnValue(of({ id: 'b', labName: 'Web', labType: null, teamId: 't2', teamName: 'Night Owls', status: LabStatus.STOPPED, serverId: 'dock-02', units: '', updatedAt: null }));
    await store.moveLab('b', 'dock-02', false);
    expect(api.moveLab).toHaveBeenCalledWith('b', 'dock-02', false);
    expect(store.cards()[1].labs.map(d => d.id)).toContain('b');

    api.moveLab.and.returnValue(throwError(() => new Error('the old copy could not be removed')));
    api.deployments.calls.reset();
    await expectAsync(store.moveLab('a', 'dock-02', true)).toBeRejected();
    expect(api.deployments).toHaveBeenCalledTimes(1);
  });
});
