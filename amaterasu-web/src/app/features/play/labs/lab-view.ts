import { formatDistanceToNowStrict } from 'date-fns';
import { LabStatus } from '../../../enums/lab-status.enum';
import { LabType } from '../../../enums/lab-type.enum';
import { DockerServiceInfo } from '../../../models/lab/docker-service-info.model';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { Lab } from '../../../models/lab/lab.model';
import { ProxmoxVM } from '../../../models/lab/proxmox-vm.model';
import { RemoteServer } from '../../../models/lab/remote-server.model';
import { LabDisplayState, StatusTone, labStateMeta } from '../../../shared/lab-status';

/** Wording and allowed actions for one team lab, shared by Home, Labs and the lab console. */

export const isVm = (lab: Lab | undefined) => lab?.labType === LabType.VIRTUAL_MACHINE;
export const isMixed = (lab: Lab | undefined) => lab?.labType === LabType.MIXED;
/** The copy has VMs: a VM or a mixed lab. */
export const hasVms = (lab: Lab | undefined) => isVm(lab) || isMixed(lab);
/** The copy has containers: a compose or a mixed lab. */
export const hasContainers = (lab: Lab | undefined) => lab?.labType === LabType.DOCKER_COMPOSE || isMixed(lab);

export function labTypeLabel(lab: Lab | undefined): string {
  switch (lab?.labType) {
    case LabType.VIRTUAL_MACHINE: return 'Proxmox VM';
    case LabType.MIXED: return 'VMs and containers';
    case LabType.DOCKER_COMPOSE: return 'Docker Compose';
    case LabType.DOCKER_CONTAINER: return 'Docker container';
    case LabType.KUBERNETES: return 'Kubernetes';
    default: return 'Lab';
  }
}

/** The lab's type in plain words, for players. */
export function plainTypeLabel(lab: Lab | undefined): string {
  switch (lab?.labType) {
    case LabType.VIRTUAL_MACHINE: return 'Virtual machines';
    case LabType.MIXED: return 'Virtual machines and containers';
    case LabType.DOCKER_COMPOSE: case LabType.DOCKER_CONTAINER: case LabType.KUBERNETES: return 'Containers';
    default: return 'Lab';
  }
}

const RUNNING = new Set<LabDisplayState>([LabStatus.ACTIVE, LabStatus.DEGRADED, LabStatus.ACTIVE_FAILED, LabStatus.FAILED_ACTIVE]);

export const isRunningState = (state: LabDisplayState) => RUNNING.has(state);

/** A copy's way in from the LAN: a Proxmox bastion VM or the service a Docker agent published. */
export interface LabBastion {
  name?: string;
  accessAddress?: string | null;
  /** The SSH port; unset or 22 for the default. */
  accessPort?: number | null;
  labSubnet?: string | null;
  uplinkBridge?: string | null;
  /** Who logs in with the copy's password. */
  user?: string | null;
}

/** The lab's way in from the LAN, if it has one. */
export function bastionOf(tracker: LabTracker | null | undefined): LabBastion | null {
  const docker = tracker?.dockerBastion;
  if (docker) {
    return { name: docker.name, accessAddress: docker.accessAddress, accessPort: docker.accessPort, labSubnet: docker.labSubnet,
      user: docker.username ?? null };
  }
  const vm = (tracker?.vms ?? []).find(machine => machine.role === 'bastion');
  return vm ? { name: vm.name, accessAddress: vm.accessAddress, accessPort: vm.accessPort, labSubnet: vm.labSubnet,
    uplinkBridge: vm.uplinkBridge, user: vm.ciuser ?? null } : null;
}

/** Who the copy's password is for: the bastion's user, else the first VM with a cloud-init user. */
export function loginUser(tracker: LabTracker | null | undefined): string | null {
  return bastionOf(tracker)?.user ?? (tracker?.vms ?? []).find(vm => vm.ciuser)?.ciuser ?? null;
}

/** The bastion's SSH port when it is not 22. */
export function bastionPort(tracker: LabTracker | null | undefined): number | null {
  const port = bastionOf(tracker)?.accessPort;
  return port && port !== 22 ? port : null;
}

/** A running VM whose guest agent has not answered yet is still starting up. */
export const startingUp = (vm: ProxmoxVM) => vm.status === 'running' && !!vm.guestAgent && vm.ready === false;

export function vmLook(vm: ProxmoxVM): { tone: StatusTone; label: string } {
  if (vm.status === 'running') {
    if (startingUp(vm)) return { tone: 'work', label: 'Starting up' };
    return { tone: 'active', label: vm.guestAgent && vm.ready ? 'Ready' : 'running' };
  }
  if (vm.status === 'paused') return { tone: 'paused', label: 'paused' };
  return { tone: 'off', label: vm.status ?? 'unknown' };
}

export interface LabCardActions {
  canOpen: boolean;
  canPause: boolean;
  canResume: boolean;
  canStartFresh: boolean;
  canStop: boolean;
  canRemove: boolean;
  canRestart: boolean;
  working: boolean;
}

export function labActions(tracker: LabTracker, state: LabDisplayState): LabCardActions {
  const working = labStateMeta(state).working;
  const running = RUNNING.has(state);
  const compose = hasContainers(tracker.labStarted);
  return {
    canOpen: !working,
    canPause: !working && running,
    canResume: !working && state === LabStatus.PAUSED,
    canStartFresh: !working && (state === LabStatus.STOPPED || state === LabStatus.FAILED || state === LabStatus.NONE),
    canStop: !working && (running || state === LabStatus.PAUSED),
    canRemove: !working && (state === LabStatus.STOPPED || state === LabStatus.FAILED || state === LabStatus.PAUSED || state === LabStatus.NONE),
    canRestart: !working && compose && state === LabStatus.DEGRADED && failedServices(tracker).length > 0,
    working,
  };
}

/**
 * What the viewer's role allows of those actions: admins and facilitators run the lifecycle, only
 * admins take a copy off its team, and everyone else only opens it.
 */
export function allowedActions(actions: LabCardActions, canRun: boolean, isAdmin: boolean): LabCardActions {
  if (canRun) return { ...actions, canRemove: actions.canRemove && isAdmin };
  return { ...actions, canPause: false, canResume: false, canStartFresh: false, canStop: false, canRemove: false, canRestart: false };
}

export type LifeStep = 'run' | 'pause' | 'stop';

/** Which lifecycle step the lab is at, for the Running, Paused, Stopped line. */
export function lifeStep(state: LabDisplayState): LifeStep | null {
  if (RUNNING.has(state) || state === 'STARTING' || state === 'RESUMING' || state === 'RESTARTING') return 'run';
  if (state === LabStatus.PAUSED || state === 'PAUSING') return 'pause';
  if (state === LabStatus.STOPPED || state === 'STOPPING') return 'stop';
  return null;
}

export function toneOf(state: LabDisplayState): StatusTone {
  return labStateMeta(state).tone;
}

export function failedServices(tracker: LabTracker): DockerServiceInfo[] {
  return (tracker.services ?? []).filter(service => service.state !== 'running');
}

/** The compose service name: the label when the API sends it, otherwise taken from the container name. */
export function serviceName(tracker: LabTracker, service: DockerServiceInfo): string {
  if (service.service) {
    return service.service;
  }
  const prefix = `${tracker.id}-`;
  const name = service.name.startsWith(prefix) ? service.name.slice(prefix.length) : service.name;
  return name.replace(/-\d+$/, '');
}

export function unitCounts(tracker: LabTracker): { up: number; total: number; noun: string } {
  if (isMixed(tracker.labStarted)) {
    const vms = tracker.vms ?? [];
    const services = tracker.services ?? [];
    return {
      up: vms.filter(vm => vm.status === 'running').length + services.filter(service => service.state === 'running').length,
      total: vms.length + services.length, noun: 'VMs and services',
    };
  }
  if (isVm(tracker.labStarted)) {
    const vms = tracker.vms ?? [];
    return { up: vms.filter(vm => vm.status === 'running').length, total: vms.length, noun: 'VMs' };
  }
  const services = tracker.services ?? [];
  return { up: services.filter(service => service.state === 'running').length, total: services.length, noun: 'services' };
}

/**
 * A VM on a shared copy has one screen for everyone, so its console is for staff unless the environment lets
 * players open it. `staff`: the viewer runs the lab.
 */
export function mayOpenConsole(tracker: LabTracker | null | undefined, staff: boolean): boolean {
  return staff || !tracker?.roomId || tracker.labStarted?.sharedConsolesForPlayers === true;
}

/** The one-line explanation under a lab's name; players (`canRun` false) get it without servers or copies. */
export function labDetail(tracker: LabTracker, state: LabDisplayState, canRun = true): string {
  const vm = isVm(tracker.labStarted);
  const { up, total, noun } = unitCounts(tracker);
  const server = tracker.remoteServer?.name ?? 'the server';
  if (!canRun) {
    const plain = playerDetail(state);
    if (plain !== null) return plain;
  }
  switch (state) {
    case LabStatus.ACTIVE: {
      const canOpen = mayOpenConsole(tracker, canRun);
      const viaConsole = canRun ? 'Reach the VMs through the Proxmox console.' : canOpen ? 'Use the console to get in.' : 'Connect with your own login.';
      if (total === 0) return vm ? `Running. ${viaConsole}` : 'Running.';
      if (!vm) return `${up} of ${total} ${noun} running.${bastionOf(tracker) ? ' SSH in through the bastion or open its terminal.' : ''}`;
      const starting = (tracker.vms ?? []).filter(startingUp).length;
      const reach = bastionOf(tracker) ? `SSH in through the bastion${canOpen ? ' or use the console' : ''}.`
        : canRun ? 'Reach them through the Proxmox console.' : viaConsole;
      return `${up} of ${total} VMs running${starting ? `, ${starting} starting up` : ''}. ${reach}`;
    }
    case LabStatus.DEGRADED: {
      const down = failedServices(tracker).map(service => serviceName(tracker, service));
      return total
        ? `${up} of ${total} ${noun} running.${down.length ? ` ${down.join(', ')} ${down.length === 1 ? 'is' : 'are'} not running.` : ''}`
        : 'Some parts of this lab are not running.';
    }
    case LabStatus.PAUSED:
      return vm ? 'VMs shut down, disks kept. Resume picks up where your team left off.'
        : isMixed(tracker.labStarted) ? 'VMs shut down and containers stopped, both kept. Resume picks up where your team left off.'
        : 'Containers kept. Resume picks up where your team left off.';
    case LabStatus.STOPPED:
      return 'This copy was destroyed. Starting again builds a fresh one.';
    case LabStatus.FAILED:
      return `The last action failed on ${server}. Start a fresh copy, or remove it from your team.`;
    case LabStatus.NONE:
      return 'Not started yet.';
    default:
      return labStateMeta(state).working ? `Working on ${server}. This usually takes under a minute.` : '';
  }
}

/** A player's line for the states that differ from staff's; null keeps the shared one. */
function playerDetail(state: LabDisplayState): string | null {
  switch (state) {
    case LabStatus.DEGRADED: return 'Some parts of this lab are not running.';
    case LabStatus.PAUSED: return 'Paused. Your progress is kept.';
    case LabStatus.STOPPED: return 'Not running right now.';
    case LabStatus.FAILED: return "Your lab couldn't start. Your instructor can start it again.";
    case 'STARTING': case 'RESUMING': case 'RESTARTING': return 'Getting your lab ready. This usually takes under a minute.';
  }
  return labStateMeta(state).working ? 'Working on it. This usually takes under a minute.' : null;
}

/** What Stop destroys, for the confirmation. */
export function stopWarning(tracker: LabTracker): string {
  if (isMixed(tracker.labStarted)) {
    return 'The cloned VMs, their networks, and the containers with their volumes and uploaded files are destroyed.';
  }
  return isVm(tracker.labStarted)
    ? 'The cloned VMs and their bridges are destroyed.'
    : 'Containers, volumes and uploaded files are removed.';
}

export function pauseHelp(tracker: LabTracker): string {
  if (isMixed(tracker.labStarted)) return 'Shuts the VMs down and stops the containers, keeping both';
  return isVm(tracker.labStarted) ? 'Shuts the VMs down and keeps their disks' : 'Stops the containers and keeps them';
}

export function changedAgo(tracker: LabTracker): string {
  const at = tracker.updatedAt ?? tracker.createdAt;
  return at ? `updated ${formatDistanceToNowStrict(at, { addSuffix: true })}` : '';
}

/** The ACTIVE server of the right kind with the most free memory, skipping servers taking no new labs. */
export function bestServer(servers: RemoteServer[]): RemoteServer | undefined {
  const active = servers.filter(server => server.remoteServerStats?.status === LabStatus.ACTIVE && !server.noNewLabs);
  return [...active].sort((a, b) => (b.remoteServerStats?.availableRam ?? 0) - (a.remoteServerStats?.availableRam ?? 0))[0];
}

export function shortId(id: string | undefined): string {
  return id ? id.slice(0, 8) : '';
}
