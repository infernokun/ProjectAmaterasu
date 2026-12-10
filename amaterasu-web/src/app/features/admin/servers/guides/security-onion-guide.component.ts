import { ChangeDetectionStrategy, Component } from '@angular/core';
import { SetupFileComponent } from './setup-file.component';
import { GUIDE_STYLES } from './guide.styles';

const PACKAGE = `cd amaterasu-so-agent
npm run package
scp dist/amaterasu-so-agent-*.tar.gz analyst@192.168.10.15:`;

const INSTALL = `tar -xzf amaterasu-so-agent-*.tar.gz && cd amaterasu-so-agent-*/
sudo sh install.sh --listen 192.168.10.15 --allow 192.168.10.10`;

const PUSH = 'lab push-dataset <lab>';

@Component({
  selector: 'app-security-onion-guide',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [SetupFileComponent],
  template: `
    <ol class="steps">
      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">Install the agent on the node</h2>
        <p class="prose">
          A small HTTPS agent on the Security Onion node loads lab datasets into it and removes them again. It uses only the
          Python Security Onion ships, so nothing else is installed. Build the package from a checkout of the repo and copy it over:
        </p>
        <app-setup-file label="From a checkout of the repo" [text]="packageCmd" />
        <p class="prose">
          Then run the installer as root on the node. <code>--listen</code> is the node's management address and <code>--allow</code>
          the Amaterasu server's.
        </p>
        <app-setup-file label="On the node" [text]="installCmd" />
        <ul class="points">
          <li>The agent listens on port <code>9443</code> (<code>--port</code> changes it; Security Onion itself uses 8443).</li>
          <li>The installer opens that port to the Amaterasu server in Security Onion's own firewall config and applies it, so
            highstates keep it. Add <code>--role</code> on a node that is not a standalone.</li>
          <li>Run it again to upgrade: the token, the certificate and the datasets stay.</li>
        </ul>
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">Add it in Admin › Servers</h2>
        <app-setup-file label="Read the token on the node" text="sudo cat /etc/amaterasu-so-agent/token" />
        <ul class="points">
          <li>Add server › Security Onion. Address: the node's management address. Agent port: <code>9443</code>.</li>
          <li>API token: the line from <code>/etc/amaterasu-so-agent/token</code>.</li>
          <li>Test connection, then Add server. Its card shows the agent's and Security Onion's versions.</li>
        </ul>
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">Give a lab a dataset</h2>
        <p class="prose">
          In Build › Environments, set the environment's <em>Security Onion dataset</em>, or <code>security_onion: &#123;dataset: NAME&#125;</code>
          in the lab's <code>lab.yaml</code>. Upload the dataset to the node from the labs repo:
        </p>
        <app-setup-file label="From the labs repo" [text]="pushCmd" />
        <p class="prose">
          The dataset is loaded while a lab using that environment runs or is paused, and removed when it stops. The lab's
          controls show its state to staff.
        </p>
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">If something fails</h2>
        <dl class="trouble">
          <dt>No answer from the node</dt>
          <dd>Check that <code>--allow</code> was the Amaterasu server's address and that the installer said "firewall applied";
            run the installer again to fix either. <code>sudo systemctl status amaterasu-so-agent</code> shows whether the agent runs.</dd>
          <dt>The token is rejected</dt>
          <dd>Paste the whole content of <code>/etc/amaterasu-so-agent/token</code>, with nothing around it.</dd>
          <dt>The dataset is missing</dt>
          <dd>It was never uploaded to this node. Run <code>lab push-dataset</code>; the lab loads it within a minute.</dd>
        </dl>
      </div></li>
    </ol>
  `,
  styles: GUIDE_STYLES,
})
export class SecurityOnionGuideComponent {
  protected readonly packageCmd = PACKAGE;
  protected readonly installCmd = INSTALL;
  protected readonly pushCmd = PUSH;
}
