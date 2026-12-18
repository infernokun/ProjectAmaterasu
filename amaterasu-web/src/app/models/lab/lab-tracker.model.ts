import { LabStatus } from "../../enums/lab-status.enum";
import { SimpleFormData, RadioQuestion } from "../simple-form-data.model";
import { StoredObject } from "../stored-object.model";
import { Team } from "../team.model";
import { DockerBastion } from "./docker-bastion.model";
import { DockerServiceInfo } from "./docker-service-info.model";
import { Lab } from "./lab.model";
import { ProxmoxVM } from "./proxmox-vm.model";
import { RemoteServer } from "./remote-server.model";

export class LabTracker extends StoredObject {
  labStarted?: Lab;
  labStatus?: LabStatus;
  labOwner?: Team;
  services?: DockerServiceInfo[];
  vms?: ProxmoxVM[];
  /** A Docker copy's published bastion; unset without one. */
  dockerBastion?: DockerBastion | null;
  remoteServer?: RemoteServer;
  /** A mixed copy's Docker host; remoteServer is its Proxmox node. */
  peerServer?: RemoteServer | null;
  bridges?: string[];
  /** A mixed copy's networks shared between its VMs and containers. */
  segments?: LabSegment[];
  /** The lab a shared copy runs for; unset for a team's copy. */
  roomId?: string | null;
  /** The copy every user without a team shares, in a lab run one copy per team. */
  solo?: boolean;
  /** The player who owns this copy, in a lab that gives each player their own; unset otherwise. */
  ownerUserId?: string | null;
  /** An author's test copy: the lab it tries. Never one of the user's own copies. */
  testRoomId?: string | null;
  /** An author's test copy: its author. */
  testerUserId?: string | null;
  /** Minutes idle before the copy pauses itself: its lab's, or the default for a player's own copy. */
  idlePauseMinutes?: number | null;
  /** A start, pause or stop in progress on the server. */
  pendingAction?: string | null;
  /** When the running copy pauses for its lifetime (ISO); unset without one. */
  expiresAt?: string | null;
  /** The last start, answer or console traffic in the copy (ISO). */
  lastActivityAt?: string | null;
  /** Extends used since the copy last started fresh. */
  extensionsUsed?: number;
  /** Why the copy was paused automatically, such as "Paused after 1 h". */
  autoPauseReason?: string | null;
  /** Players log in with their own account on this copy; staff keep the shared one. */
  playerLogins?: boolean;
  /** A team's members share one managed login on this copy; staff keep the shared one. */
  teamLogin?: boolean;

  constructor(serverResult?: any) {
    if (serverResult) {
      super(serverResult);

      this.labStarted = serverResult.labStarted;
      this.labStatus = serverResult.labStatus;
      this.labOwner = serverResult.labOwner;
      this.services = serverResult.services ?? [];
      this.vms = serverResult.vms ?? [];
      this.dockerBastion = serverResult.dockerBastion ?? null;
      this.remoteServer = serverResult.remoteServer;
      this.peerServer = serverResult.peerServer ?? null;
      this.bridges = serverResult.bridges ?? [];
      this.segments = serverResult.segments ?? [];
      this.roomId = serverResult.roomId ?? null;
      this.solo = !!serverResult.solo;
      this.ownerUserId = serverResult.ownerUserId ?? null;
      this.testRoomId = serverResult.testRoomId ?? null;
      this.testerUserId = serverResult.testerUserId ?? null;
      this.idlePauseMinutes = serverResult.idlePauseMinutes ?? null;
      this.pendingAction = serverResult.pendingAction ?? null;
      this.expiresAt = serverResult.expiresAt ?? null;
      this.lastActivityAt = serverResult.lastActivityAt ?? null;
      this.extensionsUsed = serverResult.extensionsUsed ?? 0;
      this.autoPauseReason = serverResult.autoPauseReason ?? null;
      this.playerLogins = !!serverResult.playerLogins;
      this.teamLogin = !!serverResult.teamLogin;
    }
  }
}

export class LabTrackerServicesForm extends SimpleFormData {
  constructor(
    updateResultsCB: Function = (k: any, v: any) => { },
    services?: DockerServiceInfo[],
    labTracker?: LabTracker
  ) {
    super('labTrackerServicesForm');

    this.preFilledData = new Map<string, string>([
    ]);

    this.questions.push(
      new RadioQuestion({
        label: 'Service',
        key: 'service',
        options: services!.map((service: DockerServiceInfo) => ({ key: service.name.replace(labTracker!.id + "-", ""), value: service.name, disabled: false })),
      }),
    );
    this.questions.forEach((e) => (e.cb = updateResultsCB));
  }
}

/** One network a mixed copy shares: the templates' bridge, the compose network and the SDN vnet joining them. */
export interface LabSegment {
  bridge: string;
  network: string;
  vnet: string;
  vni: number;
}
