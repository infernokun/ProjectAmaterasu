import { LabResources, ResourceContainer, ResourceCopy, ResourceUsage, ResourceVm, ServerResources } from './resources.models';

const MIB = 1024 * 1024;
const GIB = 1024 * MIB;

export function container(patch: Partial<ResourceContainer> = {}): ResourceContainer {
  return {
    id: 'c1', name: 't1-web-1', service: 'web', project: 't1', tracker: 't1', managed: true, image: 'nginx:1', state: 'running',
    health: 'healthy', startedAt: null, ipAddresses: ['10.200.0.2'], cpuCores: 0.25, cpuLimitCores: 1, memoryBytes: 64 * MIB,
    memoryLimitBytes: 512 * MIB, netRxBytes: null, netTxBytes: null, ...patch,
  };
}

export function vm(patch: Partial<ResourceVm> = {}): ResourceVm {
  return {
    vmid: 150, name: 'bastion', node: 'pve', status: 'running', template: false, cpuCores: 1, cpuLimitCores: 2, memoryBytes: GIB,
    memoryLimitBytes: 2 * GIB, uptimeSeconds: 7200, ...patch,
  };
}

export function usage(patch: Partial<ResourceUsage> = {}): ResourceUsage {
  return { containers: 1, vms: 0, running: 1, cpuCores: 0.25, cpuLimitCores: 1, memoryBytes: 64 * MIB, memoryLimitBytes: 512 * MIB, ...patch };
}

export function copy(patch: Partial<ResourceCopy> = {}): ResourceCopy {
  return {
    trackerId: 't1', label: 'Night Owls', kind: 'team', labId: 'l1', labName: 'Web shop', labType: 'DOCKER_COMPOSE', status: 'RUNNING',
    server: 'dock-1', dockerServer: null, note: null, containers: [container()], vms: [], usage: usage(), ...patch,
  };
}

export const LAB: LabResources = {
  at: '2026-12-11T10:00:00Z',
  summary: { copies: 3, running: 2, paused: 1, usage: usage({ containers: 3, vms: 1, running: 3, cpuCores: 1.25, cpuLimitCores: 4,
    memoryBytes: GIB + 64 * MIB, memoryLimitBytes: 3 * GIB }) },
  copies: [
    copy(),
    copy({ trackerId: 't2', label: 'ana', kind: 'player', labType: 'MIXED', server: 'pve-a', dockerServer: 'dock-1', vms: [vm()],
      containers: [container({ id: 'c2', tracker: 't2', service: 'db' })], usage: usage({ containers: 1, vms: 1, running: 2, cpuCores: 1.25 }) }),
    copy({ trackerId: 't3', label: 'Red Team', status: 'PAUSED', containers: [container({ id: 'c3', tracker: 't3', state: 'exited',
      cpuCores: null, memoryBytes: null })], usage: usage({ running: 0, cpuCores: 0, memoryBytes: 0 }) }),
  ],
  servers: [{ serverId: 's1', serverName: 'dock-1', serverType: 'DOCKER_HOST', reachable: true, usage: true, note: null }],
};

export const SERVER: ServerResources = {
  at: '2026-12-11T10:00:00Z', serverId: 's1', serverName: 'pve-a', serverType: 'PROXMOX',
  reach: { serverId: 's1', serverName: 'pve-a', serverType: 'PROXMOX', reachable: true, usage: true, note: null },
  host: { cpus: 16, cpuUsagePercent: 20, memoryBytes: 64 * GIB, memoryUsedBytes: 12 * GIB },
  summary: { copies: 1, running: 1, paused: 0, usage: usage({ containers: 0, vms: 1, cpuCores: 1, memoryBytes: GIB }) },
  labs: [{ labId: 'l2', labName: 'Hunt', labType: 'VIRTUAL_MACHINE', usage: usage({ containers: 0, vms: 1, cpuCores: 1 }),
    copies: [copy({ trackerId: 't9', label: 'Shared copy · Winter Range', kind: 'shared', containers: [], vms: [vm()] })] }],
  othersListed: true,
  otherContainers: [],
  otherVms: [vm({ vmid: 300, name: 'someones-vm' })],
  templates: [vm({ vmid: 9003, name: 'tpl-bastion', template: true, status: 'stopped', cpuCores: null, memoryBytes: null })],
};
