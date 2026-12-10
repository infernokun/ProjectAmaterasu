import { ChangeDetectionStrategy, Component, computed, inject, signal } from '@angular/core';
import { MAT_DIALOG_DATA, MatDialogRef } from '@angular/material/dialog';
import { RouterLink } from '@angular/router';
import { ServerType } from '../../../enums/server-type.enum';
import { errorMessage } from '../../../core/http-error';
import { IconComponent } from '../../../shared/ui/icon.component';
import { sentence } from './server-health';
import { NewServer, ServerCheck } from './servers.service';

/** What is being added: a Docker host through its agent or over SSH, a Proxmox node, or a Security Onion node. */
export type ServerKind = 'AGENT' | 'SSH' | 'PROXMOX' | 'SECURITY_ONION';

export interface AddServerData {
  validate: (server: NewServer) => Promise<ServerCheck>;
  add: (server: NewServer) => Promise<unknown>;
}

type TestState = 'idle' | 'running' | 'ok' | 'failed';

@Component({
  selector: 'app-add-server-dialog',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent, RouterLink],
  template: `
    <form class="modal" role="dialog" aria-modal="true" aria-labelledby="add-h" (submit)="$event.preventDefault(); add()">
      <div class="row between">
        <h2 class="h2" id="add-h">Add server</h2>
        <button type="button" class="iconbtn" aria-label="Close" (click)="ref.close()"><app-icon name="close" /></button>
      </div>
      <div class="seg" role="group" aria-label="Server type">
        <button type="button" [class.on]="kind() === 'AGENT'" (click)="pick('AGENT')">Docker host (agent)</button>
        <button type="button" [class.on]="kind() === 'SSH'" (click)="pick('SSH')">Docker host over SSH</button>
        <button type="button" [class.on]="kind() === 'PROXMOX'" (click)="pick('PROXMOX')">Proxmox node</button>
        <button type="button" [class.on]="kind() === 'SECURITY_ONION'" (click)="pick('SECURITY_ONION')">Security Onion</button>
      </div>
      <a class="small" [routerLink]="['/admin/servers/guide', guide().kind]" (click)="ref.close()">How to set up a {{ guide().label }}</a>
      <div class="form-grid">
        <label class="field"><span class="label">Name</span>
          <input class="input mono" [value]="name()" (input)="edit(name, $event)" [placeholder]="kind() === 'PROXMOX' ? 'pve-c' : securityOnion() ? 'so-main' : 'dock-03'" required>
        </label>
        <label class="field"><span class="label">Address</span>
          <input class="input mono" [value]="address()" (input)="edit(address, $event)" placeholder="10.20.0.13" required>
        </label>
      </div>
      @if (agent() || securityOnion()) {
        <div class="form-grid">
          <label class="field"><span class="label">Agent port</span>
            <input class="input num" type="number" min="1" max="65535" [value]="port()" (input)="edit(port, $event)">
          </label>
        </div>
        <label class="field"><span class="label">API token</span>
          <input class="input mono" type="password" autocomplete="off" [value]="apiToken()" (input)="edit(apiToken, $event)">
          <span class="help">{{ securityOnion()
            ? 'The installer writes it to /etc/amaterasu-so-agent/token on the node. Stored encrypted.'
            : 'The agent writes it to /config/token on first start. Stored encrypted.' }}</span>
        </label>
      } @else if (docker()) {
        <div class="form-grid">
          <label class="field"><span class="label">SSH port</span>
            <input class="input num" type="number" min="1" max="65535" [value]="port()" (input)="edit(port, $event)">
          </label>
          <label class="field"><span class="label">Username</span>
            <input class="input mono" autocomplete="off" [value]="username()" (input)="edit(username, $event)">
          </label>
        </div>
        <label class="field"><span class="label">Password</span>
          <input class="input" type="password" autocomplete="new-password" [value]="password()" (input)="edit(password, $event)">
          <span class="help">Stored encrypted with the server's ENCRYPTION_KEY</span>
        </label>
      } @else {
        <div class="form-grid">
          <label class="field"><span class="label">API port</span>
            <input class="input num" type="number" min="1" max="65535" [value]="port()" (input)="edit(port, $event)">
          </label>
          <label class="field"><span class="label">Node name</span>
            <input class="input mono" [value]="nodeName()" (input)="edit(nodeName, $event)" placeholder="pve-c">
          </label>
        </div>
        <label class="field"><span class="label">API token</span>
          <input class="input mono" autocomplete="off" placeholder="USER@REALM!TOKENID=SECRET" [value]="apiToken()" (input)="edit(apiToken, $event)">
          <span class="help">Format USER@REALM!TOKENID=SECRET. Stored encrypted.</span>
        </label>
      }
      @switch (test()) {
        @case ('ok') {
          <div class="banner ok" role="status"><app-icon name="check" /><div>{{ okText() }} You can add {{ name() }} now.</div></div>
          @if (warning()) {
            <div class="banner warn" role="status"><app-icon name="alert" /><div>{{ sentence(warning()) }}</div></div>
          }
        }
        @case ('failed') {
          <div class="banner bad" role="alert"><app-icon name="alert" /><div>{{ error() ? sentence(error()) : 'No answer from ' + address() + '. Check the address, port and credentials.' }}</div></div>
        }
      }
      @if (addError()) {
        <div class="banner bad" role="alert"><app-icon name="alert" /><div>{{ addError() }}</div></div>
      }
      <div class="row end">
        <button type="button" class="btn ghost" (click)="ref.close()">Cancel</button>
        <button type="button" class="btn" [disabled]="!complete() || test() === 'running'" (click)="runTest()">
          @if (test() === 'running') { <app-icon name="spinner" size="sm" [spin]="true" /> }
          Test connection
        </button>
        <button type="submit" class="btn primary" [disabled]="test() !== 'ok' || adding()">Add server</button>
      </div>
    </form>
  `,
  styles: `.seg { align-self: flex-start; }`,
})
export class AddServerDialogComponent {
  private readonly data = inject<AddServerData>(MAT_DIALOG_DATA);
  protected readonly ref = inject<MatDialogRef<AddServerDialogComponent>>(MatDialogRef);
  protected readonly sentence = sentence;

  protected readonly kind = signal<ServerKind>('AGENT');
  protected readonly agent = computed(() => this.kind() === 'AGENT');
  /** A Docker host over SSH. */
  protected readonly docker = computed(() => this.kind() === 'SSH');
  protected readonly securityOnion = computed(() => this.kind() === 'SECURITY_ONION');
  protected readonly okText = computed(() => this.agent() ? 'The agent accepted the token and Docker answers.'
    : this.docker() ? 'Connected over SSH and found Docker.'
      : this.securityOnion() ? 'The agent accepted the token and Elasticsearch answers.' : 'Token accepted by the node.');
  protected readonly guide = computed(() => this.kind() === 'PROXMOX' ? { kind: 'proxmox', label: 'Proxmox node' }
    : this.securityOnion() ? { kind: 'security-onion', label: 'Security Onion node' } : { kind: 'docker', label: 'Docker server' });
  protected readonly name = signal('');
  protected readonly address = signal('');
  protected readonly port = signal('8443');
  protected readonly username = signal('amaterasu');
  protected readonly password = signal('');
  protected readonly apiToken = signal('');
  protected readonly nodeName = signal('');
  protected readonly test = signal<TestState>('idle');
  protected readonly error = signal('');
  protected readonly warning = signal('');
  protected readonly addError = signal('');
  protected readonly adding = signal(false);

  protected readonly complete = computed(() => !!this.name().trim() && !!this.address().trim() && Number(this.port()) > 0
    && (this.agent() || this.securityOnion() ? !!this.apiToken().trim()
      : this.docker() ? !!this.username().trim() && !!this.password()
        : /^.+=.+$/.test(this.apiToken().trim()) && !!this.nodeName().trim()));

  private request(): NewServer {
    const serverType = this.kind() === 'PROXMOX' ? ServerType.PROXMOX
      : this.securityOnion() ? ServerType.SECURITY_ONION : ServerType.DOCKER_HOST;
    const base = { serverType, name: this.name().trim(), ipAddress: this.address().trim(), port: Number(this.port()) };
    if (this.securityOnion()) {
      return { ...base, apiToken: this.apiToken().trim() };
    }
    if (this.agent()) {
      return { ...base, dockerConnection: 'AGENT', apiToken: this.apiToken().trim() };
    }
    return this.docker()
      ? { ...base, dockerConnection: 'SSH', username: this.username().trim(), password: this.password() }
      : { ...base, apiToken: this.apiToken().trim(), nodeName: this.nodeName().trim() };
  }

  protected pick(kind: ServerKind): void {
    this.kind.set(kind);
    this.port.set(kind === 'PROXMOX' ? '8006' : kind === 'AGENT' ? '8443' : kind === 'SECURITY_ONION' ? '9443' : '22');
    this.apiToken.set('');
    this.test.set('idle');
  }

  /** Any change means the last test no longer applies. */
  protected edit(field: { set(value: string): void }, event: Event): void {
    field.set((event.target as HTMLInputElement).value);
    this.test.set('idle');
    this.addError.set('');
  }

  protected async runTest(): Promise<void> {
    this.test.set('running');
    this.error.set('');
    this.warning.set('');
    try {
      const check = await this.data.validate(this.request());
      this.error.set(check.reason ?? '');
      this.warning.set(check.warning ?? '');
      this.test.set(check.connected ? 'ok' : 'failed');
    } catch (error) {
      this.error.set(errorMessage(error) ?? '');
      this.test.set('failed');
    }
  }

  protected async add(): Promise<void> {
    if (this.test() !== 'ok' || this.adding()) {
      return;
    }
    this.adding.set(true);
    this.addError.set('');
    try {
      await this.data.add(this.request());
      this.ref.close(true);
    } catch (error) {
      this.addError.set(errorMessage(error) ?? 'The server could not be added.');
    } finally {
      this.adding.set(false);
    }
  }
}
