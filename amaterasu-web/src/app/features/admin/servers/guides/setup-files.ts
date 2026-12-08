/**
 * The server setup files the guides show and offer for download. They live once, in
 * src/assets/server-setup, so the app serves them offline; setup-host.sh installs the same files
 * from the event bundle, and amaterasu-rest's ProxmoxSetupGuideTest checks the Proxmox roles.
 */
export const SETUP_BASE = 'assets/server-setup/';

export interface SetupFile {
  /** Under assets/server-setup. */
  path: string;
  /** What it is, in a few words. */
  what: string;
  /** Where it goes on the server, if it is installed as is. */
  installTo?: string;
}

export const DOCKER_FILES: SetupFile[] = [
  { path: 'docker/fetch-packages.sh', what: 'Run at home: downloads Docker for one Linux release as a local package folder' },
  { path: 'docker/setup-host.sh', what: 'Run on the server: does every step of this guide from the event bundle' },
  { path: 'docker/daemon.json', what: 'Docker settings: address pools, log limits, live restore', installTo: '/etc/docker/daemon.json' },
  { path: 'docker/compose.yml', what: 'The agent service', installTo: '/opt/amaterasu-agent/compose.yml' },
  { path: 'docker/agent.env', what: "The agent's settings for this server", installTo: '/opt/amaterasu-agent/.env' },
  { path: 'docker/amaterasu-firewall.sh', what: 'Firewall rules', installTo: '/usr/local/sbin/amaterasu-firewall' },
  { path: 'docker/amaterasu-firewall.service', what: 'Applies the rules whenever Docker starts (systemd)', installTo: '/etc/systemd/system/amaterasu-firewall.service' },
  { path: 'docker/amaterasu-firewall.openrc', what: 'Applies the rules whenever Docker starts (OpenRC, Alpine)', installTo: '/etc/init.d/amaterasu-firewall' },
  { path: 'docker/amaterasu-logind.conf', what: 'Keeps running with the lid shut', installTo: '/etc/systemd/logind.conf.d/amaterasu.conf' },
  { path: 'docker/interfaces.example', what: 'Management and player VLAN on one cable (Debian, Alpine)', installTo: '/etc/network/interfaces' },
  { path: 'docker/netplan.example.yaml', what: 'Management and player VLAN on one cable (Ubuntu Server)', installTo: '/etc/netplan/60-amaterasu.yaml' },
];

export const PROXMOX_FILES: SetupFile[] = [
  { path: 'proxmox/create-user.sh', what: "Run on the node: the app's user, roles, permissions and API token" },
];

export function fileName(path: string): string {
  return path.slice(path.lastIndexOf('/') + 1);
}
