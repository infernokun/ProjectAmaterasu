import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable, map } from 'rxjs';
import { LabStatus } from '../../../enums/lab-status.enum';
import { ServerType } from '../../../enums/server-type.enum';
import { ApiResponse } from '../../../models/api-response.model';
import { EnvironmentService } from '../../../services/environment.service';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { EnvironmentStatus } from '../../play/data/play.models';
import { environmentStatus } from '../../play/labs/environment-status';
import { ServerAvailability } from './availability';
import { ServerResources } from '../../resources/resources.models';

export interface ServerStats {
  status: LabStatus | null;
  hostname?: string | null;
  osName?: string | null;
  osVersion?: string | null;
  /** GB. */
  totalRam: number;
  usedRam: number;
  availableRam: number;
  cpu: number;
  cpuUsagePercent: number;
  /** GB. */
  totalDiskSpace: number;
  usedDiskSpace: number;
  availableDiskSpace: number;
  /** Seconds. */
  uptime: number;
  /** Why the last check failed, or what an online server cannot do yet. */
  warning?: string | null;
  updatedAt?: string | null;
  /** Agent hosts: what the agent reported at the last check. */
  agentVersion?: string | null;
  dockerVersion?: string | null;
  composeVersion?: string | null;
  tlsFingerprint?: string | null;
}

/** How the API reaches a Docker host. */
export type DockerConnection = 'SSH' | 'AGENT';

export interface Server {
  id: string;
  name: string;
  ipAddress: string;
  port: number | null;
  serverType: ServerType;
  /** Docker hosts only; null for Proxmox nodes. */
  dockerConnection: DockerConnection | null;
  nodeName?: string | null;
  /** An admin stopped new labs here; labs already on it keep running. */
  noNewLabs: boolean;
  stats: ServerStats | null;
}

/** An image loaded on a Docker host. Size in bytes, when the host says. */
export interface DockerImage {
  id: string;
  repoTags: string[];
  size: number | null;
  created: string | null;
}

/** A team's lab deployed on a server. */
export interface Deployment {
  id: string;
  labName: string;
  labType: string | null;
  teamId: string | null;
  teamName: string;
  status: LabStatus;
  serverId: string | null;
  units: string;
  updatedAt: string | null;
  /** The status every view shows, from the whole copy. */
  environment?: EnvironmentStatus;
}

export interface NewServer {
  serverType: ServerType;
  dockerConnection?: DockerConnection;
  name: string;
  ipAddress: string;
  port: number;
  username?: string;
  password?: string;
  apiToken?: string;
  nodeName?: string;
}

/** A connection test: why a server cannot be used, or what a usable one cannot do yet. */
export interface ServerCheck {
  connected: boolean;
  reason?: string | null;
  warning?: string | null;
}

/** A saved server's editable fields. Credentials never come back, only whether one is stored. */
export interface ServerSettings {
  id: string;
  name: string;
  serverType: ServerType;
  ipAddress: string;
  port: number | null;
  username: string | null;
  nodeName: string | null;
  hasPassword: boolean;
  hasApiToken: boolean;
  dockerConnection: DockerConnection | null;
}

/** Changes to a saved server. Leave password and apiToken out to keep the stored ones. */
export interface ServerEdit {
  name: string;
  ipAddress: string;
  port: number;
  username?: string;
  nodeName?: string;
  password?: string;
  apiToken?: string;
}

@Injectable({ providedIn: 'root' })
export class ServersService {
  private readonly http = inject(HttpClient);
  private readonly env = inject(EnvironmentService);

  private url(path: string): string {
    return `${this.env.settings?.restUrl}${path}`;
  }

  servers(): Observable<Server[]> {
    return this.http.get<ApiResponse<any[]>>(this.url('/remote-server')).pipe(map(r => (r.data ?? []).map(toServer)));
  }

  /** Every server with every environment and whether it can start there. */
  availability(): Observable<ServerAvailability[]> {
    return this.http.get<ApiResponse<ServerAvailability[]>>(this.url('/remote-server/availability')).pipe(map(r => r.data ?? []));
  }

  deployments(): Observable<Deployment[]> {
    return this.http.get<ApiResponse<any[]>>(this.url('/lab-tracker')).pipe(map(r => (r.data ?? []).map(toDeployment)));
  }

  validate(server: NewServer): Observable<ServerCheck> {
    return this.http.post<ApiResponse<ServerCheck | boolean>>(this.url('/remote-server/validate'), server).pipe(map(r => toCheck(r.data)));
  }

  add(server: NewServer): Observable<Server> {
    return this.http.post<ApiResponse<any>>(this.url('/remote-server'), server).pipe(map(r => toServer(r.data)));
  }

  settings(serverId: string): Observable<ServerSettings> {
    return this.http.get<ApiResponse<ServerSettings>>(this.url(`/remote-server/${serverId}/settings`)).pipe(map(r => r.data));
  }

  /** Tests a saved server with edits that are not saved yet. */
  validateEdit(serverId: string, edit: ServerEdit): Observable<ServerCheck> {
    return this.http.post<ApiResponse<ServerCheck | boolean>>(this.url(`/remote-server/${serverId}/validate`), edit).pipe(map(r => toCheck(r.data)));
  }

  update(serverId: string, edit: ServerEdit): Observable<Server> {
    return this.http.put<ApiResponse<any>>(this.url(`/remote-server/${serverId}`), edit).pipe(map(r => toServer(r.data)));
  }

  /** Moves a team's lab; a deployed one only with startFresh, which destroys its copy. */
  moveLab(trackerId: string, remoteServerId: string, startFresh: boolean): Observable<Deployment> {
    return this.http.post<ApiResponse<any>>(this.url(`/lab-tracker/${trackerId}/move`), { remoteServerId, startFresh })
      .pipe(map(r => toDeployment(r.data?.labTracker)));
  }

  /** Stops or allows new labs on a server. */
  setNewLabs(serverId: string, allowed: boolean): Observable<Server> {
    return this.http.put<ApiResponse<any>>(this.url(`/remote-server/${serverId}/new-labs`), { allowed }).pipe(map(r => toServer(r.data)));
  }

  /** The images loaded on a Docker host. */
  images(serverId: string): Observable<DockerImage[]> {
    return this.http.get<ApiResponse<DockerImage[]>>(this.url(`/remote-server/${serverId}/images`)).pipe(map(r => r.data ?? []));
  }

  /** The lab copies on a server with what they use now, and what runs there that no copy owns. */
  resources(serverId: string): Observable<ServerResources> {
    return this.http.get<ApiResponse<ServerResources>>(this.url(`/remote-server/${serverId}/resources`)).pipe(map(r => r.data));
  }

  check(serverId: string): Observable<Server> {
    return this.http.post<ApiResponse<any>>(this.url(`/remote-server/${serverId}/check`), {}).pipe(map(r => toServer(r.data)));
  }

  delete(serverId: string): Observable<unknown> {
    return this.http.delete(this.url(`/remote-server/${serverId}`));
  }
}

/** Older APIs answered a bare boolean. */
export function toCheck(data: ServerCheck | boolean | null | undefined): ServerCheck {
  if (typeof data === 'boolean' || data == null) {
    return { connected: !!data };
  }
  return { connected: !!data.connected, reason: data.reason ?? null, warning: data.warning ?? null };
}

export function toServer(raw: any): Server {
  const stats = raw.remoteServerStats;
  return {
    id: raw.id,
    name: raw.name ?? 'Server',
    ipAddress: raw.ipAddress ?? '',
    port: raw.port ?? null,
    serverType: raw.serverType,
    dockerConnection: raw.serverType === ServerType.DOCKER_HOST ? (raw.dockerConnection === 'AGENT' ? 'AGENT' : 'SSH') : null,
    nodeName: raw.nodeName,
    noNewLabs: !!raw.noNewLabs,
    stats: stats ? {
      status: stats.status ?? null,
      hostname: stats.hostname,
      osName: stats.osName,
      osVersion: stats.osVersion,
      totalRam: stats.totalRam ?? 0,
      usedRam: stats.usedRam ?? 0,
      availableRam: stats.availableRam ?? 0,
      cpu: stats.cpu ?? 0,
      cpuUsagePercent: stats.cpuUsagePercent ?? 0,
      totalDiskSpace: stats.totalDiskSpace ?? 0,
      usedDiskSpace: stats.usedDiskSpace ?? 0,
      availableDiskSpace: stats.availableDiskSpace ?? 0,
      uptime: stats.uptime ?? 0,
      warning: stats.warning ?? null,
      updatedAt: stats.updatedAt ?? null,
      agentVersion: stats.agentVersion ?? null,
      dockerVersion: stats.dockerVersion ?? null,
      composeVersion: stats.composeVersion ?? null,
      tlsFingerprint: stats.tlsFingerprint ?? null,
    } : null,
  };
}

function toDeployment(raw: any): Deployment {
  const vms: any[] = raw.vms ?? [];
  const services: any[] = raw.services ?? [];
  const bridges: string[] = raw.bridges ?? [];
  let units = '';
  if (vms.length) {
    const ids: number[] = vms.map(vm => Number(vm.vmid)).filter(id => !isNaN(id)).sort((a, b) => a - b);
    units = `${vms.length} ${vms.length === 1 ? 'VM' : 'VMs'}${ids.length ? ` · VMID ${ids.length > 1 ? `${ids[0]}-${ids[ids.length - 1]}` : ids[0]}` : ''}`
      + (bridges.length ? ` · ${bridges.join(', ')}` : '');
  } else if (services.length) {
    const running = services.filter(service => service.state === 'running').length;
    units = running === services.length
      ? `${services.length} ${services.length === 1 ? 'container' : 'containers'}`
      : `${running} of ${services.length} running`;
  }
  return {
    id: raw.id,
    labName: raw.labStarted?.name ?? 'Lab',
    labType: raw.labStarted?.labType ?? null,
    teamId: raw.labOwner?.id ?? null,
    teamName: raw.labOwner?.name ?? (raw.roomId ? 'Shared' : 'No team'),
    status: raw.labStatus,
    environment: environmentStatus(new LabTracker(raw)),
    serverId: raw.remoteServer?.id ?? null,
    units,
    updatedAt: raw.updatedAt ?? null,
  };
}
