import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable, map } from 'rxjs';
import { LabType } from '../../../enums/lab-type.enum';
import { ApiResponse } from '../../../models/api-response.model';
import { EnvironmentService } from '../../../services/environment.service';
import { Server, toServer } from '../../admin/servers/servers.service';

export interface CatalogLab {
  id: string;
  name: string;
  description: string;
  version: string;
  capacity: number;
  labType: LabType;
  ready: boolean;
  /** Drafts are hidden from teams and cannot start. */
  published: boolean;
  vmIds: number[];
  createdBy: string | null;
  updatedAt: string | null;
  /** How long copies run; every limit null when they run until someone pauses them. */
  copyLifetime?: CopyLifetimeLimits;
  /** Loaded into Security Onion while a lab using it runs or is paused; null for none. */
  securityOnionDataset?: string | null;
  /** On a shared copy, players may open the VMs' consoles too; off keeps them to staff. */
  sharedConsolesForPlayers?: boolean;
  /** What one copy needs, set by its author; null figures are derived from the machines. */
  copySpec?: CopySpec;
  /** Built from base machines; Amaterasu writes its compose file. */
  machineBuilder?: boolean;
}

/** Memory in GB and CPU cores for one copy; null derives it from the templates or the services' limits. */
export interface CopySpec {
  memoryGb: number | null;
  cpuCores: number | null;
}

export const NO_SPEC: CopySpec = { memoryGb: null, cpuCores: null };

/** In minutes, except maxExtensions; null is off. */
export interface CopyLifetimeLimits {
  lifetimeMinutes: number | null;
  idlePauseMinutes: number | null;
  extendMinutes: number | null;
  maxExtensions: number | null;
}

export const NO_LIMITS: CopyLifetimeLimits = { lifetimeMinutes: null, idlePauseMinutes: null, extendMinutes: null, maxExtensions: null };

export interface LabRequest {
  name: string;
  description: string;
  version: string;
  labType: LabType;
  capacity: number;
  dockerFile?: string;
  vms?: number[];
  copyLifetime?: CopyLifetimeLimits;
  /** Left out keeps it; empty removes it. */
  securityOnionDataset?: string;
  /** Left out keeps it. */
  sharedConsolesForPlayers?: boolean;
  /** Replaces both figures; a null one is derived. */
  copySpec?: CopySpec;
  /** A new Docker environment built from base machines, without a compose file. */
  machines?: boolean;
}

/** A base image on a Docker host that machines start from (labelled amaterasu.base). */
export interface BuilderBase {
  image: string;
  id: string;
  name: string;
  description: string;
  /** bastion: players SSH in here. */
  role: 'bastion' | 'service';
  /** Where files go by default, such as /home/player. */
  files: string | null;
  port: string | null;
  /** Per-player logins are made here. */
  accounts: boolean;
}

/** An uploaded file placed in a machine. Owner null is root; mode null is 0644. */
export interface MachinePlacement {
  id: string;
  path: string;
  owner: string | null;
  mode: string | null;
}

export interface Machine {
  name: string;
  base: string;
  role: 'bastion' | 'service';
  accounts: boolean;
  setup: string | null;
  files: MachinePlacement[];
}

/** An uploaded machine file, without its bytes. */
export interface MachineFile {
  id: string;
  name: string;
  contentType: string | null;
  size: number;
  sha256: string | null;
}

/** An environment's machines as the API keeps them, with its files and the last build. */
export interface Blueprint {
  machines: Machine[];
  version: number;
  builtVersion: number | null;
  /** ISO instant. */
  builtAt: string | null;
  builtServerIds: string[];
  images: Record<string, string>;
  buildLog: Record<string, string[]>;
  files: MachineFile[];
  totalBytes: number;
  changedSinceBuild: boolean;
  ready: boolean;
  /** The compose file Amaterasu wrote at the last build; null before one. */
  compose: string | null;
}

export interface RoomSummary {
  id: string;
  name: string;
  environmentMode: 'NONE' | 'SHARED' | 'PER_TEAM' | 'PER_PLAYER';
}

/** A build: done, or the machine that failed with the agent's log; the previous build stays when one fails. */
export interface BuildOutcome {
  built: boolean;
  machine: string | null;
  server: string | null;
  message: string;
  log: string[];
  blueprint: Blueprint;
}

export interface VmTemplate {
  vmid: number;
  name: string;
  cpus: number;
  /** Bytes. */
  maxmem: number;
}

export interface NodeNetwork {
  iface: string;
  address: string | null;
  cidr: string | null;
}

/** Lab catalog authoring: labs, their compose files and the Proxmox templates they clone. */
/** A Docker host's verdict on a saved compose file (GET /labs/check). */
export interface ComposeCheck {
  valid: boolean;
  errors: string[];
  warnings: string[];
  images: string[];
  /** Images this host does not have; they do not make the file invalid. */
  missingImages: string[];
}

/** Older APIs answered a bare boolean. */
export function toComposeCheck(data: ComposeCheck | boolean | null | undefined): ComposeCheck {
  if (typeof data === 'boolean' || data == null) {
    return { valid: !!data, errors: [], warnings: [], images: [], missingImages: [] };
  }
  return { valid: !!data.valid, errors: data.errors ?? [], warnings: data.warnings ?? [], images: data.images ?? [],
    missingImages: data.missingImages ?? [] };
}

@Injectable({ providedIn: 'root' })
export class LabBuilderService {
  private readonly http = inject(HttpClient);
  private readonly env = inject(EnvironmentService);

  private url(path: string): string {
    return `${this.env.settings?.restUrl}${path}`;
  }

  labs(): Observable<CatalogLab[]> {
    return this.http.get<ApiResponse<any[]>>(this.url('/labs')).pipe(map(r => (r.data ?? []).map(toLab)));
  }

  lab(labId: string): Observable<CatalogLab> {
    return this.http.get<ApiResponse<any>>(this.url(`/labs/${labId}`)).pipe(map(r => toLab(r.data)));
  }

  servers(): Observable<Server[]> {
    return this.http.get<ApiResponse<any[]>>(this.url('/remote-server')).pipe(map(r => (r.data ?? []).map(toServer)));
  }

  templates(serverId: string): Observable<VmTemplate[]> {
    return this.http
      .get<ApiResponse<any[]>>(this.url('/proxmox/vms'), { params: { remoteServerId: serverId, template: 'true' } })
      .pipe(map(r => (r.data ?? []).map(vm => ({ vmid: vm.vmid, name: vm.name ?? `VM ${vm.vmid}`, cpus: vm.cpus ?? 0, maxmem: vm.maxmem ?? 0 }))));
  }

  /** The template's network cards, as net0 to "virtio=...,bridge=vmbr1". */
  networkCards(serverId: string, vmid: number): Observable<Record<string, string>> {
    return this.http
      .get<ApiResponse<any>>(this.url('/proxmox/config'), { params: { remoteServerId: serverId, vmid: String(vmid) } })
      .pipe(map(r => r.data?.networks ?? {}));
  }

  networks(serverId: string): Observable<NodeNetwork[]> {
    return this.http
      .get<ApiResponse<any[]>>(this.url('/proxmox/networks'), { params: { remoteServerId: serverId } })
      .pipe(map(r => (r.data ?? []).map(n => ({ iface: n.iface, address: n.address ?? null, cidr: n.cidr ?? null }))));
  }

  /** True when the API can parse the file as YAML. */
  validateYaml(content: string): Observable<boolean> {
    return this.http
      .post<ApiResponse<boolean>>(this.url('/labs/validate'), content, { headers: { 'Content-Type': 'text/plain' } })
      .pipe(map(r => !!r.data));
  }

  /** Checks the saved file on a Docker host: docker compose config, the agent's policy, and its images there. */
  checkOnServer(labId: string, serverId: string): Observable<ComposeCheck> {
    return this.http.get<ApiResponse<ComposeCheck | boolean>>(this.url(`/labs/check/${labId}/${serverId}`))
      .pipe(map(r => toComposeCheck(r.data)));
  }

  composeFile(labId: string, serverId: string): Observable<string> {
    return this.http
      .get<ApiResponse<{ yml?: string }>>(this.url(`/labs/settings/${labId}/${serverId}`))
      .pipe(map(r => r.data?.yml ?? ''));
  }

  uploadCompose(labId: string, serverId: string, content: string): Observable<unknown> {
    return this.http.post(this.url(`/labs/upload/${labId}/${serverId}`), content, { headers: { 'Content-Type': 'text/plain' } });
  }

  create(request: LabRequest, serverId: string): Observable<CatalogLab> {
    return this.http
      .post<ApiResponse<any>>(this.url('/labs'), request, { params: { remoteServerId: serverId } })
      .pipe(map(r => toLab(r.data)));
  }

  update(labId: string, request: Partial<LabRequest>): Observable<CatalogLab> {
    return this.http.put<ApiResponse<any>>(this.url(`/labs/${labId}`), request).pipe(map(r => toLab(r.data)));
  }

  publish(labId: string): Observable<CatalogLab> {
    return this.http.put<ApiResponse<any>>(this.url(`/labs/${labId}/publish`), {}).pipe(map(r => toLab(r.data)));
  }

  /** Refused with 409 while any team has the lab deployed. */
  unpublish(labId: string): Observable<CatalogLab> {
    return this.http.put<ApiResponse<any>>(this.url(`/labs/${labId}/unpublish`), {}).pipe(map(r => toLab(r.data)));
  }

  delete(labId: string): Observable<unknown> {
    return this.http.delete(this.url(`/labs/${labId}`));
  }

  /** The bases on a Docker host with the agent. */
  bases(serverId: string): Observable<BuilderBase[]> {
    return this.http.get<ApiResponse<BuilderBase[]>>(this.url('/labs/builder/bases'), { params: { remoteServerId: serverId } })
      .pipe(map(r => r.data ?? []));
  }

  blueprint(labId: string): Observable<Blueprint> {
    return this.http.get<ApiResponse<any>>(this.url(`/labs/${labId}/blueprint`)).pipe(map(r => toBlueprint(r.data)));
  }

  saveBlueprint(labId: string, machines: Machine[]): Observable<Blueprint> {
    return this.http.put<ApiResponse<any>>(this.url(`/labs/${labId}/blueprint`), { machines }).pipe(map(r => toBlueprint(r.data)));
  }

  uploadMachineFile(labId: string, file: File): Observable<MachineFile> {
    const form = new FormData();
    form.append('file', file, file.name);
    return this.http.post<ApiResponse<MachineFile>>(this.url(`/labs/${labId}/machine-files`), form).pipe(map(r => r.data));
  }

  deleteMachineFile(labId: string, fileId: string): Observable<Blueprint> {
    return this.http.delete<ApiResponse<any>>(this.url(`/labs/${labId}/machine-files/${fileId}`)).pipe(map(r => toBlueprint(r.data)));
  }

  /** The lab an environment is being built for, to go back to it. */
  room(roomId: string): Observable<RoomSummary> {
    return this.http.get<ApiResponse<any>>(this.url(`/room/${roomId}`)).pipe(map(r => ({
      id: r.data?.id ?? roomId, name: r.data?.name ?? 'the lab',
      environmentMode: r.data?.environmentId ? r.data?.environmentMode ?? 'NONE' : 'NONE',
    })));
  }

  /** Makes this environment the one the lab runs. */
  useForRoom(roomId: string, labId: string, environmentMode: string): Observable<unknown> {
    return this.http.put(this.url(`/room/${roomId}`), { environmentMode, environmentId: labId });
  }

  /** Builds every machine on the Docker hosts; can take minutes. */
  build(labId: string): Observable<BuildOutcome> {
    return this.http.post<ApiResponse<any>>(this.url(`/labs/${labId}/build`), {}).pipe(map(r => ({
      built: !!r.data?.built, machine: r.data?.machine ?? null, server: r.data?.server ?? null, message: r.data?.message ?? '',
      log: r.data?.log ?? [], blueprint: toBlueprint(r.data?.blueprint),
    })));
  }
}

function toBlueprint(raw: any): Blueprint {
  return {
    machines: (raw?.machines ?? []).map((m: any) => ({
      name: m.name, base: m.base, role: m.role === 'bastion' ? 'bastion' : 'service', accounts: !!m.accounts, setup: m.setup ?? null,
      files: (m.files ?? []).map((f: any) => ({ id: f.id, path: f.path, owner: f.owner ?? null, mode: f.mode ?? null })),
    })),
    version: raw?.version ?? 1,
    builtVersion: raw?.builtVersion ?? null,
    builtAt: raw?.builtAt ?? null,
    builtServerIds: raw?.builtServerIds ?? [],
    images: raw?.images ?? {},
    buildLog: raw?.buildLog ?? {},
    files: raw?.files ?? [],
    totalBytes: raw?.totalBytes ?? 0,
    changedSinceBuild: raw?.changedSinceBuild !== false,
    ready: !!raw?.ready,
    compose: raw?.compose ?? null,
  };
}

function toLab(raw: any): CatalogLab {
  return {
    id: raw.id,
    name: raw.name ?? 'Untitled lab',
    description: raw.description ?? '',
    version: raw.version ?? '',
    capacity: raw.capacity ?? 1,
    labType: raw.labType,
    ready: !!raw.ready,
    published: raw.published === true,
    vmIds: raw.vmIds ?? [],
    createdBy: raw.createdBy ?? null,
    updatedAt: raw.updatedAt ?? null,
    copyLifetime: {
      lifetimeMinutes: raw.copyLifetimeMinutes ?? null,
      idlePauseMinutes: raw.idlePauseMinutes ?? null,
      extendMinutes: raw.extendMinutes ?? null,
      maxExtensions: raw.maxExtensions ?? null,
    },
    securityOnionDataset: raw.securityOnionDataset ?? null,
    sharedConsolesForPlayers: raw.sharedConsolesForPlayers === true,
    copySpec: { memoryGb: raw.memoryGb ?? null, cpuCores: raw.cpuCores ?? null },
    machineBuilder: raw.machineBuilder === true,
  };
}
