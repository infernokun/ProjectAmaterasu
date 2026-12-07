import { ChangeDetectionStrategy, Component, computed } from '@angular/core';
import { httpResource } from '@angular/common/http';
import { SetupFileComponent } from './setup-file.component';
import { GUIDE_STYLES } from './guide.styles';
import { SETUP_BASE } from './setup-files';

export interface Grant {
  path: string;
  role: string;
  privileges: string[];
}

/** The ACL paths, roles and privileges create-user.sh grants, read from the script itself. */
export function grantsIn(script: string): Grant[] {
  const roles = new Map<string, string[]>();
  for (const m of script.matchAll(/pveum role add (\S+) --privs "([^"]+)"/g)) {
    roles.set(m[1], m[2].trim().split(/\s+/));
  }
  return [...script.matchAll(/pveum acl modify "?([^"\s]+)"? --users \S+ --roles (\S+)/g)].map(m => ({
    path: m[1].replace('$NODE', '<node>'), role: m[2], privileges: roles.get(m[2]) ?? [],
  }));
}

@Component({
  selector: 'app-proxmox-guide',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [SetupFileComponent],
  template: `
    <ol class="steps">
      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">The app's user, roles and API token</h2>
        <p class="prose">
          The app talks to the Proxmox API on port 8006 with an API token. Run this once as root on the node, or once per
          cluster, after setting <code>NODE</code> to the node's name. It makes the user <code>amaterasu&#64;pve</code>, one role
          per path with exactly the privileges the app checks, and a token.
        </p>
        <app-setup-file path="proxmox/create-user.sh" />
        @if (grants().length) {
          <div class="table-wrap">
            <table class="t" aria-label="Privileges the app checks">
              <thead><tr><th>Path</th><th>Role</th><th>Privileges</th></tr></thead>
              <tbody>
                @for (grant of grants(); track grant.path) {
                  <tr><td><code>{{ grant.path }}</code></td><td>{{ grant.role }}</td><td><code>{{ grant.privileges.join(' ') }}</code></td></tr>
                }
              </tbody>
            </table>
          </div>
        }
        <p class="prose">
          The token is made with privilege separation off, so it has exactly the user's permissions. Proxmox shows its secret
          once. The app wants the whole token in one line, <code>USER&#64;REALM!TOKENID=SECRET</code>:
        </p>
        <app-setup-file label="API token for Admin › Servers" text="amaterasu@pve!app=xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx" />
        <p class="prose">
          In the web UI instead: Datacenter › Permissions › Users (add <code>amaterasu</code>, realm <code>pve</code>), Roles (the
          three roles above), Permissions (add each path with its role), then API Tokens › Add, and untick Privilege Separation.
        </p>
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">Lab templates</h2>
        <ul class="points">
          <li>Give every template a cloud-init drive (Hardware › Add › CloudInit Drive) and set its user in the Cloud-Init tab.
            Each lab copy gets its own password for that user.</li>
          <li>Turn the guest agent on (Options › QEMU Guest Agent) and install <code>qemu-guest-agent</code> in the image. The app
            reads addresses and readiness from it.</li>
          <li>Tag the lab's way in with <code>bastion</code>. If its SSH is not on port 22, also tag it <code>ssh-port-2222</code>
            (with its port).</li>
          <li>Convert each VM to a template. Use the same VM ids on every Proxmox server, since labs name their templates by id.</li>
        </ul>
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">The event network</h2>
        <p class="prose">
          The node's management address is on VLAN 10 (untagged), where the admin laptop reaches it. A bastion's first NIC
          (<code>net0</code>) keeps the bridge it has in the template, and its other NICs move to private lab bridges. To put
          bastions on the player network, make <code>vmbr0</code> VLAN aware (System › Network › vmbr0 › VLAN aware) and set
          VLAN tag 20 on the bastion template's <code>net0</code>.
        </p>
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">Add it in Admin › Servers</h2>
        <ul class="points">
          <li>Add server › Proxmox node. Address: the node's management address. API port: 8006.</li>
          <li>Node name: the <code>NODE</code> above. API token: the line from step 1.</li>
          <li>Test connection, then Add server. A server card's Check runs the same test later.</li>
        </ul>
      </div></li>

      <li class="card"><div class="card-body stack">
        <h2 class="h2 step-h">If the check fails</h2>
        <dl class="trouble">
          <dt>Proxmox rejected the token</dt>
          <dd>Paste the whole <code>USER&#64;REALM!TOKENID=SECRET</code>, not only the secret. A deleted and recreated token has a new secret.</dd>
          <dt>No node called …</dt>
          <dd>The node name must match the one in the Proxmox tree, and the address must be that node's.</dd>
          <dt>The Proxmox token is missing …, or "can't deploy labs: missing …"</dt>
          <dd>The message names the path and privilege. Add it to that path's role (Datacenter › Permissions › Roles). With privilege
            separation on, the token also needs its own permission entries.</dd>
          <dt>A lab fails to start with a 403</dt>
          <dd>Proxmox wants a privilege for that call that the check does not ask for, e.g. <code>VM.Config.Cloudinit</code> or, on
            Proxmox 8 and later, <code>SDN.Use</code> on the bridges. Add the privilege named in the error to the role.</dd>
        </dl>
      </div></li>
    </ol>
  `,
  styles: GUIDE_STYLES,
})
export class ProxmoxGuideComponent {
  private readonly script = httpResource.text(() => SETUP_BASE + 'proxmox/create-user.sh');
  protected readonly grants = computed(() => (this.script.hasValue() ? grantsIn(this.script.value()) : []));
}
