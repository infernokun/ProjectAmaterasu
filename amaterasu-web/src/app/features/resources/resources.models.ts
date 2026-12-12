import { CopyEstimate, EnvironmentStatus } from '../play/data/play.models';

/** One container. CPU in cores, memory in bytes; null when not running or not measured. */
export interface ResourceContainer {
  id: string | null;
  name: string;
  service: string | null;
  project: string | null;
  tracker: string | null;
  managed: boolean;
  image: string | null;
  state: string;
  health: string | null;
  startedAt: string | null;
  ipAddresses: string[];
  cpuCores: number | null;
  cpuLimitCores: number | null;
  memoryBytes: number | null;
  memoryLimitBytes: number | null;
  netRxBytes: number | null;
  netTxBytes: number | null;
}

/** One VM as its node lists it; the limits are its vCPUs and memory. */
export interface ResourceVm {
  vmid: number;
  name: string | null;
  node: string | null;
  status: string | null;
  template: boolean;
  cpuCores: number | null;
  cpuLimitCores: number | null;
  memoryBytes: number | null;
  memoryLimitBytes: number | null;
  uptimeSeconds: number | null;
}

export interface ResourceUsage {
  containers: number;
  vms: number;
  running: number;
  cpuCores: number;
  cpuLimitCores: number;
  memoryBytes: number;
  memoryLimitBytes: number;
}

/** A server a view asked; note says why it gave no usage. */
export interface ResourceReach {
  serverId: string;
  serverName: string;
  serverType: string | null;
  reachable: boolean;
  usage: boolean;
  note: string | null;
}

export type CopyKind = 'shared' | 'team' | 'player' | 'solo';

export interface ResourceCopy {
  trackerId: string;
  label: string;
  kind: CopyKind;
  labId: string | null;
  labName: string;
  labType: string | null;
  status: EnvironmentStatus;
  server: string | null;
  dockerServer: string | null;
  note: string | null;
  containers: ResourceContainer[];
  vms: ResourceVm[];
  usage: ResourceUsage;
}

export interface ResourceSummary {
  copies: number;
  running: number;
  paused: number;
  usage: ResourceUsage;
}

/** GET /api/room/{id}/manage/resources. */
export interface LabResources {
  at: string;
  summary: ResourceSummary;
  copies: ResourceCopy[];
  servers: ResourceReach[];
  /** What one copy needs and about how many more fit now; null without an environment. */
  capacity?: CopyEstimate | null;
}

export interface LabOnServer {
  labId: string | null;
  labName: string;
  labType: string | null;
  usage: ResourceUsage;
  copies: ResourceCopy[];
}

/** GET /api/remote-server/{id}/resources. */
export interface ServerResources {
  at: string;
  serverId: string;
  serverName: string;
  serverType: string;
  reach: ResourceReach;
  host: { cpus: number; cpuUsagePercent: number; memoryBytes: number; memoryUsedBytes: number } | null;
  summary: ResourceSummary;
  labs: LabOnServer[];
  othersListed: boolean;
  otherContainers: ResourceContainer[];
  otherVms: ResourceVm[];
  templates: ResourceVm[];
}
