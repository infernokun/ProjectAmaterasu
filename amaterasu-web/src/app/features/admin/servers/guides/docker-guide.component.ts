import { ChangeDetectionStrategy, Component, computed, signal } from '@angular/core';
import { SetupFileComponent } from './setup-file.component';
import { GUIDE_STYLES } from './guide.styles';
import { DOCKER_FILES, SETUP_BASE, fileName } from './setup-files';
import { HOST_OS, HostOs, HostOsId, dockerCommands } from './host-os';

const OS_KEY = 'amaterasu.guide.host-os';

function savedOs(): HostOsId {
  try {
    const id = localStorage.getItem(OS_KEY);
    return HOST_OS.some(os => os.id === id) ? (id as HostOsId) : 'ubuntu';
  } catch {
    return 'ubuntu';
  }
}

@Component({
  selector: 'app-docker-guide',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [SetupFileComponent],
  template: `
    <div class="card"><div class="card-body pick-os">
      <div class="stack tight">
        <span class="label" id="os-h">The server's Linux</span>
        <div class="seg" role="group" aria-labelledby="os-h">
          @for (o of systems; track o.id) {
            <button type="button" [class.on]="o.id === os().id" [attr.aria-pressed]="o.id === os().id" (click)="pickOs(o)">
              {{ o.label }}</button>
          }
        </div>
      </div>
      @if (os().releases.length > 1) {
        <div class="stack tight">
          <span class="label" id="release-h">Release</span>
          <div class="seg" role="group" aria-labelledby="release-h">
            @for (r of os().releases; track r.key) {
              <button type="button" [class.on]="r.key === release()" [attr.aria-pressed]="r.key === release()"
                      (click)="releaseKey.set(r.key)">{{ r.label }}</button>
            }
          </div>
        </div>
      }
    </div></div>

    <ol class="steps">
      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">Install {{ os().label }}</h2>
        <p class="prose">
          A Docker server is an amd64 machine running Docker and the Amaterasu agent. The app talks only to the agent, over HTTPS on
          the management network. Players reach lab bastions on the player network. The server never needs the internet: Docker,
          the agent and the labs come from the event bundle.
        </p>
        <ul class="points">
          @switch (os().id) {
            @case ('ubuntu') {
              <li>Ubuntu 26.04 LTS or 24.04 LTS. Kubuntu, Xubuntu and Ubuntu Server use the same packages. A desktop is fine:
                it costs about 1 to 1.5 GB of RAM that labs could use.</li>
              <li>On Ubuntu Server, leave <strong>docker</strong> unticked under "Featured server snaps", and tick
                <strong>Install OpenSSH server</strong>. The snap's confinement keeps the agent out of the folders it needs;
                Docker comes from the bundle instead.</li>
              <li>Kubuntu has no SSH server by default. While it still has internet, <code>sudo apt install openssh-server</code>.</li>
            }
            @case ('debian') {
              <li>Debian 13 or 12. In the installer's software selection, untick every desktop environment (or keep one, at the
                cost of RAM) and keep <strong>SSH server</strong> and <strong>standard system utilities</strong>.</li>
              <li>Leave the root password empty: the installer then sets up <code>sudo</code> for your user, which the commands below use.</li>
            }
            @case ('fedora') {
              <li>Fedora 45 or 44: Server, or a desktop edition such as the KDE Plasma one.</li>
              <li>On a desktop edition, turn SSH on while you set it up: <code>sudo systemctl enable --now sshd</code>.</li>
              <li><code>firewalld</code> is on and SELinux enforces; both stay on. Step "Firewall" opens the agent's port.</li>
            }
            @case ('el') {
              <li>RHEL, Rocky Linux or AlmaLinux 10 or 9, with the "Server" or "Minimal Install" base environment. Leave out the
                "Container Management" group: its <code>runc</code> clashes with Docker's <code>containerd.io</code>.</li>
              <li>A minimal install can lack <code>tar</code>, which unpacking the bundle needs. Add it while online, or from the
                install media.</li>
              <li><code>firewalld</code> is on and SELinux enforces; both stay on. Step "Firewall" opens the agent's port.</li>
            }
            @case ('alpine') {
              <li>Alpine 3.24 or 3.23, from the "standard" image, installed to disk with <code>setup-alpine</code> (the
                <code>sys</code> disk mode), with OpenSSH. The commands below run as root.</li>
              <li>Alpine uses OpenRC, not systemd: the guide installs an OpenRC service for the firewall rules.</li>
            }
          }
          <li>Give it a host name such as <code>lab-1</code>, and set the clock before the event (there is no NTP offline).</li>
        </ul>
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">Networks</h2>
        <p class="prose">
          One cable carries both networks: management untagged (VLAN 10, e.g. <code>192.168.10.11</code>) and players tagged as
          VLAN 20 (e.g. <code>192.168.20.11</code>). There is no gateway.
        </p>
        @for (net of os().networks; track net.tool) {
          @if (os().networks.length > 1) { <h3 class="h3">{{ net.when }}</h3> }
          @switch (net.tool) {
            @case ('nmcli') {
              <app-setup-file label="Add both connections (use your device's name)" [text]="cmd().nmcli" />
            }
            @case ('netplan') {
              <app-setup-file path="docker/netplan.example.yaml" installTo="/etc/netplan/60-amaterasu.yaml" />
              <app-setup-file label="Apply and check" [text]="cmd().netplan" />
            }
            @case ('interfaces') {
              @if (os().id === 'alpine') {
                <p class="prose">
                  BusyBox's <code>ip</code> cannot make the VLAN, so install <code>iproute2</code> first: during
                  <code>setup-alpine</code> while online (<code>apk add iproute2</code>), or from the bundle.
                </p>
                <app-setup-file label="iproute2 from the bundle" [text]="cmd().iproute2" />
              }
              <app-setup-file path="docker/interfaces.example" installTo="/etc/network/interfaces" />
              <app-setup-file label="Apply and check" [text]="cmd().interfaces" />
            }
          }
        }
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">At home: the bundle</h2>
        <p class="prose">
          With internet, build the event bundle with the lab server parts: the Docker packages for
          <code>{{ release() }}</code> (from <code>fetch-packages.sh</code>), the agent image and the lab images, in
          <code>lab-server/</code>. Several systems fit in one bundle: <code>--host-os ubuntu-26.04,el-10</code>. Copy the bundle,
          its <code>.sha256</code> and <code>setup-host.sh</code> to a USB stick.
        </p>
        <app-setup-file label="From a checkout of the repo" [text]="cmd().bundle" />
        <app-setup-file path="docker/fetch-packages.sh" />
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">The quick way</h2>
        <p class="prose">
          <code>setup-host.sh</code> does every step below from the bundle and installs exactly the files shown here. It reads
          <code>/etc/os-release</code> to pick the bundle's packages for this system. It prints where the token is, never the
          token itself. Running it again, with a newer bundle, upgrades Docker, the images and the agent.
        </p>
        <app-setup-file label="On the server" [text]="cmd().quick" />
        <app-setup-file path="docker/setup-host.sh" />
        <p class="prose">Then go on with "Add it in Admin › Servers" further down. The steps in between do the same by hand.</p>
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">By hand: Docker from the bundle</h2>
        <p class="prose">
          The bundle's lab server files go to <code>/opt/amaterasu-lab-server</code>, as with <code>setup-host.sh</code>.
          The package manager uses only the bundle's folder, so it never reaches for the network, and keeps packages the server
          already has.
        </p>
        <app-setup-file label="Unpack and check" [text]="cmd().unpack" />
        <app-setup-file label="Install Docker" [text]="cmd().docker" />
        <p class="prose">
          Docker's own networks must stay off <code>192.168.10.0/24</code> and <code>192.168.20.0/24</code>. Logs are capped, and
          <code>live-restore</code> keeps labs running while Docker restarts.
        </p>
        <app-setup-file path="docker/daemon.json" installTo="/etc/docker/daemon.json" />
        <app-setup-file label="Install it" [text]="cmd().daemon" />
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">By hand: stay awake with the lid shut</h2>
        @if (os().init === 'systemd') {
          <p class="prose">
            Masking the sleep targets also stops desktops that handle the lid themselves, such as KDE Plasma, from suspending.
          </p>
          <app-setup-file path="docker/amaterasu-logind.conf" installTo="/etc/systemd/logind.conf.d/amaterasu.conf" />
          <app-setup-file label="Install it and mask sleep" [text]="cmd().awake" />
        } @else {
          <p class="prose">
            Without <code>elogind</code> nothing suspends on the lid, unless an <code>acpid</code> rule says so. With
            <code>elogind</code>, the same settings go in its folder and apply on the next boot.
          </p>
          <app-setup-file path="docker/amaterasu-logind.conf" installTo="/etc/elogind/logind.conf.d/amaterasu.conf" />
          <app-setup-file label="Install it if elogind is there, and check acpid" [text]="cmd().awake" />
        }
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">By hand: the agent</h2>
        <p class="prose">Load the agent and lab images. The agent never pulls an image, so every image a lab uses must be loaded here.</p>
        <app-setup-file label="Load the images" [text]="cmd().images" />
        <p class="prose">
          The agent runs from <code>/opt/amaterasu-agent</code> with host networking. It listens on the management address
          (<code>AGENT_LISTEN</code>, port 8443) and publishes lab bastions on the player address, from
          <code>AGENT_BASTION_PORTS</code>. Its certificate, key and token are made on the first start in
          <code>/etc/amaterasu-agent</code>.
        </p>
        <app-setup-file path="docker/compose.yml" installTo="/opt/amaterasu-agent/compose.yml" />
        <app-setup-file path="docker/agent.env" installTo="/opt/amaterasu-agent/.env" />
        <app-setup-file label="Start it" [text]="cmd().agent" />
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">By hand: the token and certificate</h2>
        <p class="prose">
          The token is in <code>/etc/amaterasu-agent/token</code> (root only), the certificate in <code>tls.crt</code> and its key
          in <code>tls.key</code> next to it. Read the token on the server yourself. The app never shows or logs it.
        </p>
        <app-setup-file label="Read the token and the certificate's fingerprint" [text]="cmd().token" />
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">By hand: firewall</h2>
        <div class="table-wrap">
          <table class="t" aria-label="Ports on a Docker server">
            <thead><tr><th>Port</th><th>Only on</th><th>For</th></tr></thead>
            <tbody>
              <tr><td><code>8443</code></td><td>the management interface</td><td>The agent; only the admin laptop needs it</td></tr>
              <tr><td><code>22000-22999</code></td><td>the player interface</td><td>Lab bastions</td></tr>
              <tr><td><code>22</code></td><td>the management interface</td><td>SSH for organizers</td></tr>
            </tbody>
          </table>
        </div>
        <p class="prose">
          Ports Docker publishes skip the host's own firewall, because Docker's rules run first, so the bastion rule goes in <code>DOCKER-USER</code>.
          The agent uses host networking, so its rule goes in <code>INPUT</code>. Linux accepts a packet for any of its addresses on
          any interface, so the rules match the interface, not only the address. Containers may not open connections out of Docker
          or reach the server's own services. The agent adds its own rules for its lab bridges (<code>amlab+</code>);
          these cover the interfaces and every other Docker bridge.
        </p>
        <app-setup-file path="docker/amaterasu-firewall.sh" installTo="/usr/local/sbin/amaterasu-firewall" />
        @if (os().init === 'systemd') {
          <app-setup-file path="docker/amaterasu-firewall.service" installTo="/etc/systemd/system/amaterasu-firewall.service" />
        } @else {
          <app-setup-file path="docker/amaterasu-firewall.openrc" installTo="/etc/init.d/amaterasu-firewall" />
        }
        <app-setup-file label="Install it (use your interface names)" [text]="cmd().firewall" />
        @if (os().firewall === 'ufw') {
          <p class="prose">
            Ubuntu's <code>ufw</code> is off unless you turned it on. If it is on, it drops the agent's port too, so allow it on the
            management interface. Bastion ports pass, since Docker's rules come first.
          </p>
          <app-setup-file label="If ufw is on" [text]="cmd().hostFirewall" />
        } @else if (os().firewall === 'firewalld') {
          <p class="prose">
            <code>firewalld</code> is on by default and drops the agent's port, so open it in the management interface's zone.
            Bastion ports pass: Docker adds its own <code>docker</code> zone for what it publishes.
          </p>
          <app-setup-file label="Open the agent's port" [text]="cmd().hostFirewall" />
        }
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">Add it in Admin › Servers</h2>
        <ul class="points">
          <li>Add server › Docker agent. Address: the management address (<code>192.168.10.11</code>). Port: <code>8443</code>.</li>
          <li>Token: paste the line from <code>/etc/amaterasu-agent/token</code>.</li>
          <li>Test connection, then Add server. A server card's Check runs the same test later.</li>
        </ul>
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">Upgrade the agent</h2>
        <p class="prose">Run <code>setup-host.sh</code> with the new bundle, or by hand:</p>
        <app-setup-file label="Load the new image and restart" [text]="cmd().upgrade" />
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">If something fails</h2>
        <dl class="trouble">
          <dt>The token is rejected</dt>
          <dd>Paste the whole content of <code>/etc/amaterasu-agent/token</code>, with nothing around it. Emptying
            <code>/etc/amaterasu-agent</code> makes a new token and certificate on the next start, so paste the new token.</dd>
          <dt>The certificate does not match</dt>
          <dd>The certificate is made once, for the management address, the host name and <code>AGENT_TLS_SANS</code>. After an address
            change, or when <code>/etc/amaterasu-agent</code> was emptied, compare the fingerprint above with the one the app reports,
            edit the server and test it again. To make a new certificate: <code>{{ os().sudo }}docker compose down</code>, delete
            <code>tls.crt</code> and <code>tls.key</code>, then <code>{{ os().sudo }}docker compose up -d</code>.</dd>
          <dt>The agent cannot reach Docker</dt>
          <dd><code>/v1/health</code> says degraded, or <code>{{ os().sudo }}docker compose logs agent</code> shows "Cannot connect to the Docker daemon".
            Check <code>{{ cmd().dockerStatus }}</code>, and that <code>compose.yml</code> mounts <code>/var/run/docker.sock</code>.</dd>
          <dt>Images missing on the server</dt>
          <dd>Starting a lab fails with <code>images_missing</code> and the image names. <code>{{ os().sudo }}docker images 'amaterasu-labs/*'</code>
            lists what is loaded; load <code>lab-images.tar</code> from the bundle again.</dd>
          <dt>No answer from the server</dt>
          <dd>From the admin laptop, <code>curl -k https://192.168.10.11:8443/healthz</code> should answer
            <code>{{ '{' }}"status": "ok"{{ '}' }}</code>. If not, check <code>AGENT_LISTEN</code> in <code>.env</code> and
            <code>MGMT_IF</code> in <code>/etc/default/amaterasu-firewall</code>.</dd>
        </dl>
      </div></li>
    </ol>

    <section class="card" aria-labelledby="downloads-h">
      <div class="card-body stack">
        <h2 class="h2" id="downloads-h">All files</h2>
        <p class="prose">The same files are in the event bundle, in <code>lab-server/setup/</code>.</p>
        <div class="table-wrap">
          <table class="t">
            <thead><tr><th>File</th><th>What it is</th><th>Goes to</th></tr></thead>
            <tbody>
              @for (file of files; track file.path) {
                <tr>
                  <td><a class="mono" [href]="base + file.path" [attr.download]="name(file.path)">{{ name(file.path) }}</a></td>
                  <td>{{ file.what }}</td>
                  <td>@if (file.installTo) { <code>{{ file.installTo }}</code> }</td>
                </tr>
              }
            </tbody>
          </table>
        </div>
      </div>
    </section>
  `,
  styles: GUIDE_STYLES + `
    section.card { margin-top: 16px; }
    .card:has(.pick-os) { margin-bottom: 16px; }
    .pick-os { display: flex; flex-wrap: wrap; gap: 12px 24px; align-items: flex-end; }
    .label { font-size: 12px; font-weight: 600; color: var(--text-2); }
    .h3 { margin: 4px 0 0; font-size: 14px; font-weight: 600; }
  `,
})
export class DockerGuideComponent {
  protected readonly systems = HOST_OS;
  private readonly osId = signal<HostOsId>(savedOs());
  protected readonly os = computed(() => HOST_OS.find(o => o.id === this.osId())!);
  /** The picked release, if it belongs to the picked system; else the newest. */
  protected readonly releaseKey = signal('');
  protected readonly release = computed(() => {
    const releases = this.os().releases;
    return releases.some(r => r.key === this.releaseKey()) ? this.releaseKey() : releases[0].key;
  });
  protected readonly cmd = computed(() => dockerCommands(this.os(), this.release()));
  protected readonly files = DOCKER_FILES;
  protected readonly base = SETUP_BASE;
  protected readonly name = fileName;

  protected pickOs(os: HostOs): void {
    this.osId.set(os.id);
    try {
      localStorage.setItem(OS_KEY, os.id);
    } catch {
      // Private mode: the choice lasts this visit
    }
  }
}
