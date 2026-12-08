import { ChangeDetectionStrategy, Component } from '@angular/core';
import { SetupFileComponent } from './setup-file.component';
import { GUIDE_STYLES } from './guide.styles';
import { DOCKER_FILES, SETUP_BASE, fileName } from './setup-files';

const APT = `-o Dir::Etc::SourceList=/tmp/amaterasu.list -o Dir::Etc::SourceParts=- -o APT::Get::List-Cleanup=0`;

/** Commands the guide shows. Files come from assets/server-setup instead, as served. */
export const DOCKER_COMMANDS = {
  bundle: `ops/event/make-bundle.sh 1a2b3c4 --lab-server --out /media/$USER/USBSTICK`,
  network: `sudo systemctl restart networking\nip -br addr`,
  quick: `sha256sum -c amaterasu-1a2b3c4.tar.gz.sha256
sudo bash setup-host.sh amaterasu-1a2b3c4.tar.gz --management-address 192.168.10.11 --player-address 192.168.20.11`,
  unpack: `sudo mkdir -p /opt/amaterasu-lab-server
sudo tar -xzf amaterasu-1a2b3c4.tar.gz -C /opt/amaterasu-lab-server --strip-components=2 --wildcards '*/lab-server/*'
cd /opt/amaterasu-lab-server/debs && sha256sum -c --quiet SHA256SUMS && echo packages ok`,
  docker: `echo "deb [trusted=yes] file:/opt/amaterasu-lab-server/debs ./" > /tmp/amaterasu.list
sudo apt-get ${APT} update
sudo apt-get ${APT} install -y --no-install-recommends docker-ce docker-ce-cli containerd.io docker-compose-plugin`,
  daemon: `sudo install -D -m 644 /opt/amaterasu-lab-server/setup/daemon.json /etc/docker/daemon.json
sudo systemctl restart docker`,
  awake: `sudo install -D -m 644 /opt/amaterasu-lab-server/setup/amaterasu-logind.conf /etc/systemd/logind.conf.d/amaterasu.conf
sudo systemctl kill -s HUP systemd-logind
sudo systemctl mask sleep.target suspend.target hibernate.target hybrid-sleep.target suspend-then-hibernate.target`,
  images: `sudo docker load -i /opt/amaterasu-lab-server/agent-image.tar
sudo docker load -i /opt/amaterasu-lab-server/lab-images.tar
sudo docker images amaterasu-docker-agent    # the TAG column is AGENT_TAG`,
  agent: `sudo mkdir -p /opt/amaterasu-agent /etc/amaterasu-agent /var/lib/amaterasu-agent
sudo chmod 700 /etc/amaterasu-agent /var/lib/amaterasu-agent
sudo install -m 644 /opt/amaterasu-lab-server/setup/compose.yml /opt/amaterasu-agent/compose.yml
sudo install -m 600 /opt/amaterasu-lab-server/setup/agent.env /opt/amaterasu-agent/.env
sudo nano /opt/amaterasu-agent/.env           # the CHANGE-ME lines
cd /opt/amaterasu-agent && sudo docker compose up -d
sudo docker compose ps                        # STATUS shows (healthy) after a few seconds`,
  token: `sudo cat /etc/amaterasu-agent/token
sudo openssl x509 -in /etc/amaterasu-agent/tls.crt -noout -fingerprint -sha256`,
  firewall: `printf 'MGMT_IF=enp1s0\\nPLAYER_IF=enp1s0.20\\nAGENT_PORT=8443\\nBASTION_PORTS=22000-22999\\n' | sudo tee /etc/default/amaterasu-firewall
sudo install -m 755 /opt/amaterasu-lab-server/setup/amaterasu-firewall.sh /usr/local/sbin/amaterasu-firewall
sudo install -m 644 /opt/amaterasu-lab-server/setup/amaterasu-firewall.service /etc/systemd/system/amaterasu-firewall.service
sudo systemctl daemon-reload && sudo systemctl enable --now amaterasu-firewall
sudo iptables -S DOCKER-USER`,
  upgrade: `sudo docker load -i /opt/amaterasu-lab-server/agent-image.tar  # unpack the new bundle there first
sudo docker images amaterasu-docker-agent       # the new tag
sudo nano /opt/amaterasu-agent/.env             # AGENT_TAG=<new tag>
cd /opt/amaterasu-agent && sudo docker compose up -d`,
};

@Component({
  selector: 'app-docker-guide',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [SetupFileComponent],
  template: `
    <ol class="steps">
      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">Install Debian 13</h2>
        <p class="prose">
          A Docker server is a Debian 13 (amd64) machine running Docker and the Amaterasu agent. The app talks only to the agent,
          over HTTPS on the management network. Players reach lab bastions on the player network. The server never needs the internet.
        </p>
        <ul class="points">
          <li>In the installer's software selection, untick every desktop environment and keep <strong>SSH server</strong> and
            <strong>standard system utilities</strong>.</li>
          <li>Leave the root password empty: the installer then sets up <code>sudo</code> for your user, which the commands below use.</li>
          <li>Give it a host name such as <code>lab-1</code>, and set the clock before the event (there is no NTP offline).</li>
        </ul>
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">Networks</h2>
        <p class="prose">
          One cable carries both networks: management untagged (VLAN 10, e.g. <code>192.168.10.11</code>) and players tagged as
          VLAN 20 (e.g. <code>192.168.20.11</code>). There is no gateway.
        </p>
        <app-setup-file path="docker/interfaces.example" installTo="/etc/network/interfaces" />
        <app-setup-file label="Apply and check" [text]="cmd.network" />
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">At home: the bundle</h2>
        <p class="prose">
          With internet, build the event bundle with the lab server parts: the Docker packages for Debian 13 (from
          <code>fetch-packages.sh</code>), the agent image and the lab images, in <code>lab-server/</code>. Copy the bundle, its
          <code>.sha256</code> and <code>setup-host.sh</code> to a USB stick.
        </p>
        <app-setup-file label="From a checkout of the repo" [text]="cmd.bundle" />
        <app-setup-file path="docker/fetch-packages.sh" />
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">The quick way</h2>
        <p class="prose">
          <code>setup-host.sh</code> does every step below from the bundle and installs exactly the files shown here. It prints where
          the token is, never the token itself. Running it again, with a newer bundle, upgrades Docker, the images and the agent.
        </p>
        <app-setup-file label="On the server" [text]="cmd.quick" />
        <app-setup-file path="docker/setup-host.sh" />
        <p class="prose">Then go on with "Add it in Admin › Servers" further down. The steps in between do the same by hand.</p>
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">By hand: Docker from the bundle</h2>
        <p class="prose">
          The bundle's lab server files go to <code>/opt/amaterasu-lab-server</code>, as with <code>setup-host.sh</code>: apt reads the
          package folder as its own user, which cannot read home folders. apt uses only that folder, so it never reaches for the
          network, and keeps packages the server already has.
        </p>
        <app-setup-file label="Unpack and check" [text]="cmd.unpack" />
        <app-setup-file label="Install Docker" [text]="cmd.docker" />
        <p class="prose">
          Docker's own networks must stay off <code>192.168.10.0/24</code> and <code>192.168.20.0/24</code>. Logs are capped, and
          <code>live-restore</code> keeps labs running while Docker restarts.
        </p>
        <app-setup-file path="docker/daemon.json" installTo="/etc/docker/daemon.json" />
        <app-setup-file label="Install it" [text]="cmd.daemon" />
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">By hand: stay awake with the lid shut</h2>
        <app-setup-file path="docker/amaterasu-logind.conf" installTo="/etc/systemd/logind.conf.d/amaterasu.conf" />
        <app-setup-file label="Install it and mask sleep" [text]="cmd.awake" />
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">By hand: the agent</h2>
        <p class="prose">Load the agent and lab images. The agent never pulls an image, so every image a lab uses must be loaded here.</p>
        <app-setup-file label="Load the images" [text]="cmd.images" />
        <p class="prose">
          The agent runs from <code>/opt/amaterasu-agent</code> with host networking. It listens on the management address
          (<code>AGENT_LISTEN</code>, port 8443) and publishes lab bastions on the player address, from
          <code>AGENT_BASTION_PORTS</code>. Its certificate, key and token are made on the first start in
          <code>/etc/amaterasu-agent</code>.
        </p>
        <app-setup-file path="docker/compose.yml" installTo="/opt/amaterasu-agent/compose.yml" />
        <app-setup-file path="docker/agent.env" installTo="/opt/amaterasu-agent/.env" />
        <app-setup-file label="Start it" [text]="cmd.agent" />
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">By hand: the token and certificate</h2>
        <p class="prose">
          The token is in <code>/etc/amaterasu-agent/token</code> (root only), the certificate in <code>tls.crt</code> and its key
          in <code>tls.key</code> next to it. Read the token on the server yourself. The app never shows or logs it.
        </p>
        <app-setup-file label="Read the token and the certificate's fingerprint" [text]="cmd.token" />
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
          Ports Docker publishes skip ufw, because Docker's rules run first, so the bastion rule goes in <code>DOCKER-USER</code>.
          The agent uses host networking, so its rule goes in <code>INPUT</code>. Linux accepts a packet for any of its addresses on
          any interface, so the rules match the interface, not only the address. Containers may not open connections out of Docker
          or reach the server's own services. The agent adds its own rules for its lab bridges (<code>amlab+</code>);
          these cover the interfaces and every other Docker bridge.
        </p>
        <app-setup-file path="docker/amaterasu-firewall.sh" installTo="/usr/local/sbin/amaterasu-firewall" />
        <app-setup-file path="docker/amaterasu-firewall.service" installTo="/etc/systemd/system/amaterasu-firewall.service" />
        <app-setup-file label="Install it (use your interface names)" [text]="cmd.firewall" />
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
        <app-setup-file label="Load the new image and restart" [text]="cmd.upgrade" />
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
            edit the server and test it again. To make a new certificate: <code>sudo docker compose down</code>, delete
            <code>tls.crt</code> and <code>tls.key</code>, then <code>sudo docker compose up -d</code>.</dd>
          <dt>The agent cannot reach Docker</dt>
          <dd><code>/v1/health</code> says degraded, or <code>sudo docker compose logs agent</code> shows "Cannot connect to the Docker daemon".
            Check <code>systemctl status docker</code>, and that <code>compose.yml</code> mounts <code>/var/run/docker.sock</code>.</dd>
          <dt>Images missing on the server</dt>
          <dd>Starting a lab fails with <code>images_missing</code> and the image names. <code>sudo docker images 'amaterasu-labs/*'</code>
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
  styles: GUIDE_STYLES + ` section.card { margin-top: 16px; }`,
})
export class DockerGuideComponent {
  protected readonly cmd = DOCKER_COMMANDS;
  protected readonly files = DOCKER_FILES;
  protected readonly base = SETUP_BASE;
  protected readonly name = fileName;
}
