/**
 * The Linux systems a Docker lab server can run, as the guide's tabs. Each release has a package set
 * in the event bundle (fetch-packages.sh --list); setup-host.sh picks the same one from /etc/os-release.
 */
export type HostOsId = 'ubuntu' | 'debian' | 'fedora' | 'el' | 'alpine';
export type Family = 'apt' | 'dnf' | 'apk';
/** How the server's network is set: NetworkManager (desktops, Fedora, RHEL), netplan (Ubuntu Server) or ifupdown. */
export type NetworkTool = 'nmcli' | 'netplan' | 'interfaces';

export interface HostRelease {
  /** The package set's key, as fetch-packages.sh --os and the bundle's lab-server/packages/ name it. */
  key: string;
  label: string;
}

export interface HostOs {
  id: HostOsId;
  label: string;
  family: Family;
  init: 'systemd' | 'openrc';
  /** Newest first; the first is the default. */
  releases: HostRelease[];
  /** Network setups to show, the usual one first, each with when it applies. */
  networks: { tool: NetworkTool; when: string }[];
  /** A host firewall that is on by default and would drop the agent's port. */
  firewall?: 'ufw' | 'firewalld';
  /** "sudo " where admins use sudo; Alpine is set up as root. */
  sudo: string;
}

export const HOST_OS: HostOs[] = [
  {
    id: 'ubuntu', label: 'Ubuntu / Kubuntu', family: 'apt', init: 'systemd', sudo: 'sudo ', firewall: 'ufw',
    releases: [{ key: 'ubuntu-26.04', label: '26.04 LTS' }, { key: 'ubuntu-24.04', label: '24.04 LTS' }],
    networks: [
      { tool: 'nmcli', when: 'Kubuntu and other desktop flavours (NetworkManager)' },
      { tool: 'netplan', when: 'Ubuntu Server' },
    ],
  },
  {
    id: 'debian', label: 'Debian', family: 'apt', init: 'systemd', sudo: 'sudo ',
    releases: [{ key: 'debian-13', label: '13 (trixie)' }, { key: 'debian-12', label: '12 (bookworm)' }],
    networks: [
      { tool: 'interfaces', when: 'Without a desktop (ifupdown)' },
      { tool: 'nmcli', when: 'With a desktop (NetworkManager)' },
    ],
  },
  {
    id: 'fedora', label: 'Fedora', family: 'dnf', init: 'systemd', sudo: 'sudo ', firewall: 'firewalld',
    releases: [{ key: 'fedora-45', label: '45' }, { key: 'fedora-44', label: '44' }],
    networks: [{ tool: 'nmcli', when: 'NetworkManager' }],
  },
  {
    id: 'el', label: 'RHEL / Rocky / Alma', family: 'dnf', init: 'systemd', sudo: 'sudo ', firewall: 'firewalld',
    releases: [{ key: 'el-10', label: '10' }, { key: 'el-9', label: '9' }],
    networks: [{ tool: 'nmcli', when: 'NetworkManager' }],
  },
  {
    id: 'alpine', label: 'Alpine', family: 'apk', init: 'openrc', sudo: '',
    releases: [{ key: 'alpine-3.24', label: '3.24' }, { key: 'alpine-3.23', label: '3.23' }],
    networks: [{ tool: 'interfaces', when: 'ifupdown-ng' }],
  },
];

export const DOCKER_PACKAGES: Record<Family, string> = {
  apt: 'docker-ce docker-ce-cli containerd.io docker-compose-plugin',
  dnf: 'docker-ce docker-ce-cli containerd.io docker-compose-plugin iptables-nft',
  apk: 'docker docker-cli-compose docker-openrc iproute2',
};

const LAB = '/opt/amaterasu-lab-server';
const BUNDLE = 'amaterasu-1a2b3c4';

/** The commands the guide shows for one system and release. Files come from assets/server-setup instead. */
export function dockerCommands(os: HostOs, key: string) {
  const s = os.sudo;
  const pkgs = `${LAB}/packages/${key}`;
  const systemd = os.init === 'systemd';
  const install = {
    apt: `echo "deb [trusted=yes] copy:${pkgs} ./" > /tmp/amaterasu.list
APT="-o Dir::Etc::SourceList=/tmp/amaterasu.list -o Dir::Etc::SourceParts=- -o APT::Get::List-Cleanup=0"
${s}apt-get $APT update
${s}apt-get $APT install -y --no-install-recommends ${DOCKER_PACKAGES.apt}`,
    dnf: `${s}dnf install -y --disablerepo='*' --repofrompath=amaterasu,${pkgs} --setopt=amaterasu.gpgcheck=0 \\
  --setopt=install_weak_deps=False ${DOCKER_PACKAGES.dnf}
iptables -V        # must say (nf_tables), where the agent's rules are; if it says legacy:
${s}alternatives --set iptables /usr/sbin/iptables-nft`,
    apk: `apk add --no-network --allow-untrusted --repositories-file /dev/null --repository ${pkgs} \\
  ${DOCKER_PACKAGES.apk}`,
  }[os.family];
  return {
    bundle: `ops/event/make-bundle.sh 1a2b3c4 --lab-server --host-os ${key} --out /media/$USER/USBSTICK`,
    nmcli: `nmcli device                      # the wired device, e.g. enp1s0
IF=enp1s0
${s}nmcli connection add type ethernet ifname $IF con-name amaterasu-mgmt connection.autoconnect-priority 100 \\
  ipv4.method manual ipv4.addresses 192.168.10.11/24 ipv6.method disabled
${s}nmcli connection add type vlan dev $IF id 20 ifname $IF.20 con-name amaterasu-players \\
  ipv4.method manual ipv4.addresses 192.168.20.11/24 ipv6.method disabled
${s}nmcli radio wifi off             # a lab server stays on the cable
${s}nmcli connection up amaterasu-mgmt && ${s}nmcli connection up amaterasu-players
ip -br addr`,
    netplan: `${s}install -m 600 60-amaterasu.yaml /etc/netplan/60-amaterasu.yaml
${s}netplan apply
ip -br addr`,
    interfaces: os.id === 'alpine'
      ? `rc-service networking restart\nip addr`
      : `${s}systemctl restart networking\nip -br addr`,
    // BusyBox's ip cannot make VLANs; iproute2 is in the bundle's Alpine packages
    iproute2: `mkdir -p ${LAB}
tar -xzf ${BUNDLE}.tar.gz -C ${LAB} --strip-components=2 ${BUNDLE}/lab-server
apk add --no-network --allow-untrusted --repositories-file /dev/null --repository ${pkgs} iproute2`,
    quick: `sha256sum -c ${BUNDLE}.tar.gz.sha256
${s}sh setup-host.sh ${BUNDLE}.tar.gz --management-address 192.168.10.11 --player-address 192.168.20.11`,
    unpack: `${s}mkdir -p ${LAB}
${s}tar -xzf ${BUNDLE}.tar.gz -C ${LAB} --strip-components=2 ${BUNDLE}/lab-server
cd ${pkgs} && sha256sum -c SHA256SUMS >/dev/null && echo packages ok`,
    docker: install,
    daemon: `${s}install -D -m 644 ${LAB}/setup/daemon.json /etc/docker/daemon.json
${systemd ? `${s}systemctl enable docker containerd\n${s}systemctl restart docker` : 'rc-update add docker default\nrc-service docker restart'}`,
    awake: systemd
      ? `${s}install -D -m 644 ${LAB}/setup/amaterasu-logind.conf /etc/systemd/logind.conf.d/amaterasu.conf
${s}systemctl kill -s HUP systemd-logind
${s}systemctl mask sleep.target suspend.target hibernate.target hybrid-sleep.target suspend-then-hibernate.target`
      : `ls /etc/elogind 2>/dev/null && install -D -m 644 ${LAB}/setup/amaterasu-logind.conf /etc/elogind/logind.conf.d/amaterasu.conf
grep -ril lid /etc/acpi 2>/dev/null     # any acpid rule here must not suspend`,
    images: `${s}docker load -i ${LAB}/agent-image.tar
${s}docker load -i ${LAB}/lab-images.tar
${s}docker images amaterasu-docker-agent    # the TAG column is AGENT_TAG`,
    agent: `${s}mkdir -p /opt/amaterasu-agent /etc/amaterasu-agent /var/lib/amaterasu-agent
${s}chmod 700 /etc/amaterasu-agent /var/lib/amaterasu-agent
${s}install -m 644 ${LAB}/setup/compose.yml /opt/amaterasu-agent/compose.yml
${s}install -m 600 ${LAB}/setup/agent.env /opt/amaterasu-agent/.env
${s}vi /opt/amaterasu-agent/.env              # the CHANGE-ME lines
cd /opt/amaterasu-agent && ${s}docker compose up -d
${s}docker compose ps                        # STATUS shows (healthy) after a few seconds`,
    token: `${s}cat /etc/amaterasu-agent/token
${s}openssl x509 -in /etc/amaterasu-agent/tls.crt -noout -fingerprint -sha256`,
    firewall: `${systemd ? '' : 'mkdir -p /etc/default\n'}printf 'MGMT_IF=enp1s0\\nPLAYER_IF=enp1s0.20\\nAGENT_PORT=8443\\nBASTION_PORTS=22000-22999\\n' | ${s}tee /etc/default/amaterasu-firewall
${s}install -m 755 ${LAB}/setup/amaterasu-firewall.sh /usr/local/sbin/amaterasu-firewall
${systemd
  ? `${s}install -m 644 ${LAB}/setup/amaterasu-firewall.service /etc/systemd/system/amaterasu-firewall.service
${s}systemctl daemon-reload && ${s}systemctl enable --now amaterasu-firewall`
  : `install -m 755 ${LAB}/setup/amaterasu-firewall.openrc /etc/init.d/amaterasu-firewall
rc-update add amaterasu-firewall default && rc-service amaterasu-firewall start`}
${s}iptables -S DOCKER-USER`,
    hostFirewall: os.firewall === 'ufw'
      ? `${s}ufw status                                 # only if it says active:
${s}ufw allow in on enp1s0 to any port 8443 proto tcp`
      : `${s}firewall-cmd --permanent --zone="$(firewall-cmd --get-zone-of-interface=enp1s0)" --add-port=8443/tcp
${s}firewall-cmd --reload`,
    upgrade: `${s}docker load -i ${LAB}/agent-image.tar  # unpack the new bundle there first
${s}docker images amaterasu-docker-agent       # the new tag
${s}vi /opt/amaterasu-agent/.env               # AGENT_TAG=<new tag>
cd /opt/amaterasu-agent && ${s}docker compose up -d`,
    dockerStatus: systemd ? 'systemctl status docker' : 'rc-service docker status',
  };
}
