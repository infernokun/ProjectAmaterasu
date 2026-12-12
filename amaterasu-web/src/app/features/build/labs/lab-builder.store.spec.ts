import { TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { LabStatus } from '../../../enums/lab-status.enum';
import { LabType } from '../../../enums/lab-type.enum';
import { ServerType } from '../../../enums/server-type.enum';
import { LabsStore } from '../../../core/stores/labs.store';
import { Server } from '../../admin/servers/servers.service';
import { CatalogLab, LabBuilderService } from './lab-builder.service';
import { LabBuilderStore, datasetProblem, limitValue, specValue } from './lab-builder.store';

const server = (id: string, type: ServerType, status: LabStatus | null = LabStatus.ACTIVE): Server => ({
  id, name: id, ipAddress: '10.0.0.1', port: 22, serverType: type, noNewLabs: false,
  dockerConnection: type === ServerType.DOCKER_HOST ? 'SSH' : null,
  stats: status ? {
    status, totalRam: 32, usedRam: 8, availableRam: 24, cpu: 8, cpuUsagePercent: 10,
    totalDiskSpace: 500, usedDiskSpace: 100, availableDiskSpace: 400, uptime: 100,
  } : null,
});

const lab = (patch: Partial<CatalogLab> = {}): CatalogLab => ({
  id: 'lab1', name: 'API Abuse Basics', description: 'A JSON API', version: '1.0.0', capacity: 10,
  labType: LabType.DOCKER_COMPOSE, ready: false, published: false, vmIds: [], createdBy: null, updatedAt: null, ...patch,
});

const flush = () => new Promise(resolve => setTimeout(resolve));

describe('LabBuilderStore', () => {
  let api: jasmine.SpyObj<LabBuilderService>;

  beforeEach(() => {
    api = jasmine.createSpyObj<LabBuilderService>('LabBuilderService', [
      'servers', 'lab', 'templates', 'networks', 'networkCards', 'validateYaml', 'checkOnServer', 'composeFile', 'uploadCompose', 'create', 'update',
      'publish', 'unpublish',
    ]);
    api.servers.and.returnValue(of([
      server('dock-01', ServerType.DOCKER_HOST, LabStatus.OFFLINE),
      server('dock-02', ServerType.DOCKER_HOST),
      server('pve-a', ServerType.PROXMOX),
    ]));
    api.templates.and.returnValue(of([
      { vmid: 9002, name: 'win-dc-2022', cpus: 2, maxmem: 4 * 1024 ** 3 },
      { vmid: 9001, name: 'kali-2026.3', cpus: 2, maxmem: 4 * 1024 ** 3 },
    ]));
    api.networks.and.returnValue(of([{ iface: 'vmbr1', address: null, cidr: '10.10.0.1/24' }]));
    api.validateYaml.and.returnValue(of(true));
    TestBed.configureTestingModule({
      providers: [LabBuilderStore, { provide: LabBuilderService, useValue: api }, { provide: LabsStore, useValue: { load: jasmine.createSpy('load') } }],
    });
  });

  it('starts a compose lab on an online Docker host', async () => {
    const store = TestBed.inject(LabBuilderStore);
    await store.init(null);
    expect(store.serverId()).toBe('dock-02');
    expect(store.isCompose()).toBeTrue();
    expect(store.canSave()).toBeFalse();
    store.update({ name: 'API Abuse Basics' });
    expect(store.canSave()).toBeTrue();
    store.setCompose('services: [oops');
    expect(store.canSave()).toBeFalse();
  });

  it('validates compose files and saves new ones with their file', async () => {
    const store = TestBed.inject(LabBuilderStore);
    await store.init(null);
    store.update({ name: 'API Abuse Basics', capacity: 4 });
    store.setCompose('services:\n  api:\n    image: api:1\n    mem_limit: 2g\n');

    await store.validate();
    expect(store.validated()).toBeTrue();
    expect(store.results().map(r => r.title)).toContain('Save to check it on dock-02');
    expect(store.capacityCheck().memory.text).toBe('8 of 24 GB');

    api.create.and.returnValue(of(lab({ capacity: 4 })));
    await store.save();
    const [request, serverId] = api.create.calls.mostRecent().args;
    expect(serverId).toBe('dock-02');
    expect(request).toEqual(jasmine.objectContaining({ labType: LabType.DOCKER_COMPOSE, capacity: 4, dockerFile: store.compose() }));
    expect(store.labId()).toBe('lab1');
    expect(store.dirty()).toBeFalse();
  });

  it('edits a compose lab and uploads the file only when it changed', async () => {
    api.lab.and.returnValue(of(lab()));
    api.composeFile.and.returnValue(of('services:\n  web:\n    image: nginx\n'));
    api.update.and.returnValue(of(lab({ description: 'Changed' })));
    api.uploadCompose.and.returnValue(of({}));
    api.checkOnServer.and.returnValue(of({ valid: true, errors: [], warnings: [], images: ['nginx'], missingImages: [] }));
    const store = TestBed.inject(LabBuilderStore);
    await store.init('lab1');
    await flush();

    expect(api.composeFile).toHaveBeenCalledWith('lab1', 'dock-02');
    expect(store.composeChanged()).toBeFalse();
    await store.validate();
    expect(store.results().map(r => r.title)).toContain('dock-02 accepts the file');
    expect(store.results().map(r => r.title)).toContain('Every image is on dock-02');

    store.update({ description: 'Changed' });
    await store.save();
    expect(api.uploadCompose).not.toHaveBeenCalled();

    store.setCompose('services:\n  web:\n    image: nginx:1.27\n');
    await store.save();
    expect(api.uploadCompose).toHaveBeenCalledWith('lab1', 'dock-02', 'services:\n  web:\n    image: nginx:1.27\n');
  });

  it('shows why a host refuses the file and which images it lacks', async () => {
    api.lab.and.returnValue(of(lab()));
    api.composeFile.and.returnValue(of('services:\n  web:\n    image: nginx\n'));
    api.checkOnServer.and.returnValue(of({
      valid: false, errors: ['service web: privileged is not allowed'], warnings: [], images: ['nginx'], missingImages: ['nginx'],
    }));
    const store = TestBed.inject(LabBuilderStore);
    await store.init('lab1');
    await flush();

    await store.validate();

    const results = store.results();
    expect(results.find(r => r.title === 'dock-02 does not accept the file')?.body).toBe('service web: privileged is not allowed');
    expect(results.find(r => r.title === 'dock-02 does not have nginx')?.tone).toBe('warn');
  });

  it('builds VM labs from Proxmox templates and checks their bridges', async () => {
    api.networkCards.and.callFake((_: string, vmid: number) =>
      of(vmid === 9001 ? { net0: 'virtio=AA,bridge=vmbr1' } : { net0: 'virtio=BB,bridge=vmbr9' }));
    const store = TestBed.inject(LabBuilderStore);
    await store.init(null);
    store.setType(LabType.VIRTUAL_MACHINE);
    await flush();

    expect(store.serverId()).toBe('pve-a');
    expect(store.templates().map(t => t.vmid)).toEqual([9001, 9002]);
    store.toggleTemplate(9001);
    store.toggleTemplate(9002);
    expect(store.perCopy()).toEqual({ cpus: 4, memoryGb: 8 });

    await store.validate();
    const titles = store.results().map(r => r.title);
    expect(titles).toContain('2 templates found on pve-a');
    expect(titles).toContain('Each team copy gets a private copy of vmbr1');
    expect(titles).toContain('vmbr9 does not exist on pve-a');
    expect(store.validated()).toBeFalse();
  });

  it('builds mixed labs from templates and a compose file sharing a bridge', async () => {
    api.networkCards.and.returnValue(of({ net0: 'virtio=AA,bridge=vmbr1' }));
    api.create.and.callFake(request => of({ id: 'lab9', ...request, vmIds: request.vms ?? [], published: false, ready: false } as unknown as CatalogLab));
    const store = TestBed.inject(LabBuilderStore);
    await store.init(null);
    store.setType(LabType.MIXED);
    await flush();
    expect(store.serverId()).toBe('pve-a');
    store.update({ name: 'Grid' });
    store.toggleTemplate(9001);
    store.setCompose('services:\n  hmi:\n    image: nginx:1.27-alpine\n    mem_limit: 1g\n    networks: [vmbr2]\nnetworks:\n  vmbr2: {}\n');
    expect(store.perCopy()).toEqual({ cpus: 2, memoryGb: 5 });

    await store.validate();
    expect(store.results().map(r => r.title)).toContain('No network is shared between the VMs and the containers');

    store.setCompose('services:\n  hmi:\n    image: nginx:1.27-alpine\n    mem_limit: 1g\n    networks: [vmbr1]\nnetworks:\n  vmbr1: {}\n');
    await store.validate();
    const titles = store.results().map(r => r.title);
    expect(titles).toContain('vmbr1 is shared with the containers');
    expect(titles).toContain('A Docker host checks the saved file within a minute');
    expect(api.checkOnServer).not.toHaveBeenCalled();

    await store.save();
    const request = api.create.calls.mostRecent().args[0];
    expect(request.labType).toBe(LabType.MIXED);
    expect(request.vms).toEqual([9001]);
    expect(request.dockerFile).toContain('vmbr1');
  });

  it('keeps a compose draft from publishing until a Docker host accepted the saved file', async () => {
    api.lab.and.returnValue(of(lab()));
    api.composeFile.and.returnValue(of('services:\n  web:\n    image: nginx\n'));
    const store = TestBed.inject(LabBuilderStore);
    await store.init('lab1');
    await flush();
    expect(store.published()).toBeFalse();
    expect(store.publishBlocker()).toContain('Validate first');

    store.update({ description: 'Changed' });
    expect(store.publishBlocker()).toBe('Save the draft, then validate it on a Docker host');
  });

  it('publishes a ready lab, saving first, and unpublishes it', async () => {
    api.lab.and.returnValue(of(lab({ labType: LabType.VIRTUAL_MACHINE, ready: true, vmIds: [9001] })));
    api.update.and.returnValue(of(lab({ labType: LabType.VIRTUAL_MACHINE, ready: true, vmIds: [9001], description: 'Changed' })));
    api.publish.and.returnValue(of(lab({ labType: LabType.VIRTUAL_MACHINE, ready: true, vmIds: [9001], published: true })));
    api.unpublish.and.returnValue(of(lab({ labType: LabType.VIRTUAL_MACHINE, ready: true, vmIds: [9001], published: false })));
    const store = TestBed.inject(LabBuilderStore);
    await store.init('lab1');
    await flush();
    store.update({ description: 'Changed' });
    expect(store.publishBlocker()).toBeNull();

    await store.publish();
    expect(api.update).toHaveBeenCalled();
    expect(api.publish).toHaveBeenCalledWith('lab1');
    expect(store.published()).toBeTrue();
    expect(store.dirty()).toBeFalse();

    await store.unpublish();
    expect(api.unpublish).toHaveBeenCalledWith('lab1');
    expect(store.published()).toBeFalse();
  });

  it('loads, edits and saves the copy lifetime with the rest of the environment', async () => {
    const limits = { lifetimeMinutes: 60, idlePauseMinutes: null, extendMinutes: 15, maxExtensions: 2 };
    api.lab.and.returnValue(of(lab({ labType: LabType.VIRTUAL_MACHINE, ready: true, vmIds: [9001], copyLifetime: limits })));
    api.update.and.returnValue(of(lab({ labType: LabType.VIRTUAL_MACHINE, ready: true, vmIds: [9001] })));
    const store = TestBed.inject(LabBuilderStore);
    await store.init('lab1');
    await flush();
    expect(store.lifetime()).toEqual(limits);
    expect(store.dirty()).toBeFalse();

    store.setLifetime({ idlePauseMinutes: 30, maxExtensions: null });
    expect(store.dirty()).toBeTrue();
    await store.save();

    expect(api.update.calls.mostRecent().args[1].copyLifetime)
      .toEqual({ lifetimeMinutes: 60, idlePauseMinutes: 30, extendMinutes: 15, maxExtensions: null });
  });

  it('loads and saves what one copy needs, which replaces the templates in the capacity check', async () => {
    api.lab.and.returnValue(of(lab({ labType: LabType.VIRTUAL_MACHINE, ready: true, vmIds: [9001],
      copySpec: { memoryGb: null, cpuCores: 1 } })));
    api.update.and.returnValue(of(lab({ labType: LabType.VIRTUAL_MACHINE, ready: true, vmIds: [9001] })));
    const store = TestBed.inject(LabBuilderStore);
    await store.init('lab1');
    await flush();
    expect(store.spec()).toEqual({ memoryGb: null, cpuCores: 1 });
    expect(store.derived()).toEqual({ cpus: 2, memoryGb: 4 });
    expect(store.perCopy()).toEqual({ cpus: 1, memoryGb: 4 });
    expect(store.hasSpec()).toBeTrue();

    store.setSpec({ memoryGb: 1.5 });
    expect(store.dirty()).toBeTrue();
    expect(store.perCopy()).toEqual({ cpus: 1, memoryGb: 1.5 });
    expect(store.capacityCheck().memory.text).toBe('15 of 24 GB');
    await store.save();
    expect(api.update.calls.mostRecent().args[1].copySpec).toEqual({ memoryGb: 1.5, cpuCores: 1 });
  });

  it('reads a per-copy figure as derived when empty or 0, else at least 0.1', () => {
    expect(specValue('', 1024)).toBeNull();
    expect(specValue('0', 1024)).toBeNull();
    expect(specValue('-2', 1024)).toBeNull();
    expect(specValue('0.04', 1024)).toBe(0.1);
    expect(specValue('1.556', 1024)).toBe(1.56);
    expect(specValue('5000', 1024)).toBe(1024);
  });

  it('sends the shared-copy console setting with VM environments only', async () => {
    api.lab.and.returnValue(of(lab({ labType: LabType.VIRTUAL_MACHINE, ready: true, vmIds: [9001], sharedConsolesForPlayers: true })));
    api.update.and.returnValue(of(lab({ labType: LabType.VIRTUAL_MACHINE, ready: true, vmIds: [9001] })));
    const store = TestBed.inject(LabBuilderStore);
    await store.init('lab1');
    await flush();
    expect(store.sharedConsoles()).toBeTrue();
    store.setSharedConsoles(false);
    expect(store.dirty()).toBeTrue();
    await store.save();
    expect(api.update.calls.mostRecent().args[1].sharedConsolesForPlayers).toBeFalse();

    TestBed.resetTestingModule();
    TestBed.configureTestingModule({
      providers: [LabBuilderStore, { provide: LabBuilderService, useValue: api }, { provide: LabsStore, useValue: { load: jasmine.createSpy('load') } }],
    });
    const compose = TestBed.inject(LabBuilderStore);
    await compose.init(null);
    compose.update({ name: 'API Abuse Basics' });
    api.create.and.returnValue(of(lab()));
    await compose.save();
    expect('sharedConsolesForPlayers' in api.create.calls.mostRecent().args[0]).toBeFalse();
  });

  it('creates an environment with a Security Onion dataset only when one is given, and refuses a bad name', async () => {
    api.servers.and.returnValue(of([server('pve-a', ServerType.PROXMOX), server('so-main', ServerType.SECURITY_ONION)]));
    api.create.and.returnValue(of(lab({ labType: LabType.VIRTUAL_MACHINE, vmIds: [9001] })));
    const store = TestBed.inject(LabBuilderStore);
    await store.init(null);
    store.setType(LabType.VIRTUAL_MACHINE);
    await flush();
    expect(store.serversForType().map(s => s.id)).toEqual(['pve-a']);
    store.update({ name: 'Hunt' });
    store.toggleTemplate(9001);
    await store.save();
    expect('securityOnionDataset' in api.create.calls.mostRecent().args[0]).toBeFalse();

    store.setDataset('Dead Air');
    expect(store.datasetProblem()).toContain('lowercase letters');
    expect(store.canSave()).toBeFalse();
    expect(store.publishBlocker()).toBe('Fix the Security Onion dataset name first');
    store.setDataset(' netwatch-dead-air ');
    expect(store.canSave()).toBeTrue();
  });

  it('sends the dataset on edit only when it changed, and empty to remove it', async () => {
    api.lab.and.returnValue(of(lab({ labType: LabType.VIRTUAL_MACHINE, ready: true, vmIds: [9001], securityOnionDataset: 'dead-air' })));
    api.update.and.callFake((_id, request) => of(lab({ labType: LabType.VIRTUAL_MACHINE, ready: true, vmIds: [9001],
      securityOnionDataset: request.securityOnionDataset === undefined ? 'dead-air' : request.securityOnionDataset || null })));
    const store = TestBed.inject(LabBuilderStore);
    await store.init('lab1');
    await flush();
    expect(store.dataset()).toBe('dead-air');

    store.update({ name: 'Hunt 2' });
    await store.save();
    expect('securityOnionDataset' in api.update.calls.mostRecent().args[1]).toBeFalse();

    store.setDataset('netwatch-dead-air');
    await store.save();
    expect(api.update.calls.mostRecent().args[1].securityOnionDataset).toBe('netwatch-dead-air');

    store.setDataset('  ');
    await store.save();
    expect(api.update.calls.mostRecent().args[1].securityOnionDataset).toBe('');
    expect(store.original()?.securityOnionDataset).toBeNull();
  });

  it('checks dataset names as the agent does', () => {
    expect(datasetProblem('')).toBeNull();
    expect(datasetProblem('dead-air')).toBeNull();
    expect(datasetProblem('a')).not.toBeNull();
    expect(datasetProblem('-air')).not.toBeNull();
    expect(datasetProblem('Dead_Air')).not.toBeNull();
    expect(datasetProblem('a'.repeat(63))).toBeNull();
    expect(datasetProblem('a'.repeat(64))).not.toBeNull();
  });

  it('starts new environments without limits', async () => {
    const store = TestBed.inject(LabBuilderStore);
    await store.init(null);
    expect(store.lifetime()).toEqual({ lifetimeMinutes: null, idlePauseMinutes: null, extendMinutes: null, maxExtensions: null });
  });

  it('reads a typed limit: empty or below 1 is off, the rest whole and capped', () => {
    expect(limitValue('', 100)).toBeNull();
    expect(limitValue('0', 100)).toBeNull();
    expect(limitValue('-4', 100)).toBeNull();
    expect(limitValue('abc', 100)).toBeNull();
    expect(limitValue('45.4', 100)).toBe(45);
    expect(limitValue('500', 100)).toBe(100);
  });
});
