import { ChangeDetectionStrategy, Component, Injector, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { Clipboard } from '@angular/cdk/clipboard';
import { NgTemplateOutlet } from '@angular/common';
import { firstValueFrom } from 'rxjs';
import { errorMessage } from '../../../core/http-error';
import { SessionStore } from '../../../core/stores/session.store';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { IconComponent } from '../../../shared/ui/icon.component';
import { MonoIdComponent } from '../../../shared/ui/mono-id.component';
import { PlayApiService } from '../data/play-api.service';
import { ACCESS_VERSION } from './access-version';
import { bastionOf, loginUser } from './lab-view';

/**
 * How to get into a lab copy: SSH to its bastion when it has one, and the copy's VM password.
 * The password is fetched only when someone asks to see or copy it, except on a copy with player logins, where
 * each player's own login is fetched (and made, the first time, which takes a few seconds) as soon as it shows.
 */
@Component({
  selector: 'app-lab-access',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [NgTemplateOutlet, IconComponent, MonoIdComponent],
  template: `
    @if (bastion(); as b) {
      <section class="access stack tight" [attr.aria-label]="'SSH access to ' + labName()">
        <div class="row between head">
          <strong class="row tight-row"><app-icon name="terminal" size="sm" />SSH access</strong>
          <span class="small muted">through {{ b.name }}</span>
        </div>
        @if (command(); as cmd) {
          <div class="cmd"><app-mono-id [value]="cmd" [copyable]="true" label="SSH command" /></div>
        } @else {
          <div class="small muted row tight-row" role="status"><app-icon name="spinner" size="sm" [spin]="true" />Waiting for the bastion's address…</div>
        }
        <ng-container *ngTemplateOutlet="secret" />
        @if (!compact()) {
          <div class="small dim">
            @if (b.labSubnet) {
              The lab network is <span class="mono">{{ b.labSubnet }}</span>; reach its hosts from the bastion.
            } @else {
              Reach the lab's hosts from the bastion.
            }
          </div>
          <pre class="code tips" aria-label="SSH tips">{{ tips() }}</pre>
        }
      </section>
    } @else if (user()) {
      <section class="access stack tight" [attr.aria-label]="'VM login for ' + labName()">
        <strong class="row tight-row"><app-icon name="key" size="sm" />VM login</strong>
        <ng-container *ngTemplateOutlet="secret" />
      </section>
    }

    <ng-template #secret>
      <div class="row secret">
        <span class="small muted">User</span>
        @if (preparing()) {
          <span class="small muted row tight-row" role="status" data-testid="preparing"><app-icon name="spinner" size="sm" [spin]="true" />Preparing your login…</span>
        } @else {
          <span class="mono" data-testid="user">{{ user() ?? '-' }}</span>
        }
        <span class="small muted">Password</span>
        <span class="mono pw" [class.masked]="!shown()" data-testid="password">{{ shown() && password() ? password() : '••••••••••••' }}</span>
        <button type="button" class="btn sm ghost" (click)="toggle()" [disabled]="loading()" [attr.aria-pressed]="shown()">
          <app-icon [name]="loading() ? 'spinner' : 'eye'" size="sm" [spin]="loading()" />{{ shown() ? 'Hide' : 'Show' }}</button>
        <button type="button" class="btn sm ghost" (click)="copyPassword()" [disabled]="loading()">
          <app-icon [name]="copied() ? 'check' : 'copy'" size="sm" />{{ copied() ? 'Copied' : 'Copy' }}</button>
      </div>
      @if (personal() && !compact()) {
        <div class="small dim">This login is yours alone; others on this copy have their own.</div>
      }
      @if (error()) {
        <div class="small s-bad" role="alert">{{ error() }}</div>
      }
    </ng-template>
  `,
  styles: `
    :host { display: block; }
    .access { border: 1px solid var(--border); border-radius: 10px; background: var(--surface-2); padding: 12px 14px; }
    .head { gap: 8px; }
    .tight-row { gap: 6px; align-items: center; }
    .cmd { display: flex; min-width: 0; }
    .secret { gap: 8px; align-items: center; flex-wrap: wrap; }
    .pw { min-width: 10ch; }
    .masked { letter-spacing: 1px; color: var(--text-3); }
    .tips { font-size: 12px; padding: 10px 12px; }
  `,
})
export class LabAccessComponent {
  private readonly api = inject(PlayApiService);
  private readonly clipboard = inject(Clipboard);
  private readonly version = inject(ACCESS_VERSION, { optional: true });
  private readonly injector = inject(Injector);

  readonly tracker = input.required<LabTracker>();
  /** Card size: the command and password, no tips. */
  readonly compact = input(false);

  private readonly trackerId = computed(() => this.tracker().id);
  protected readonly bastion = computed(() => bastionOf(this.tracker()));
  /** Players get a managed login on this copy, their own or their team's (staff keep the shared one). */
  private readonly playerLogins = computed(() => !!this.tracker().playerLogins || !!this.tracker().teamLogin);
  /** The caller's own login name, once the API has made it. */
  private readonly ownUser = signal<string | null>(null);
  protected readonly personal = computed(() => this.ownUser() !== null);
  protected readonly user = computed(() => this.ownUser() ?? loginUser(this.tracker()));
  protected readonly labName = computed(() => this.tracker().labStarted?.name ?? 'this lab');
  /** The bastion's SSH port, when it isn't the default 22. */
  private readonly port = computed(() => {
    const port = this.bastion()?.accessPort;
    return port && port !== 22 ? port : null;
  });
  protected readonly command = computed(() => {
    const address = this.bastion()?.accessAddress;
    const port = this.port();
    return address ? `ssh ${port ? `-p ${port} ` : ''}${this.user() ?? 'user'}@${address}` : null;
  });
  protected readonly tips = computed(() => {
    const login = `${this.user() ?? 'user'}@${this.bastion()?.accessAddress ?? '<bastion>'}`;
    const port = this.port();
    return [
      `# A lab host, jumping through the bastion`,
      `ssh -J ${login}${port ? `:${port}` : ''} user@<lab-host>`,
      `# A lab web server at http://localhost:8080`,
      `ssh ${port ? `-p ${port} ` : ''}-L 8080:<lab-host>:80 ${login}`,
    ].join('\n');
  });

  protected readonly password = signal<string | null>(null);
  protected readonly shown = signal(false);
  protected readonly loading = signal(false);
  protected readonly copied = signal(false);
  protected readonly error = signal('');
  protected readonly preparing = computed(() => this.playerLogins() && this.loading() && !this.ownUser());
  private timer?: ReturnType<typeof setTimeout>;

  constructor() {
    // A fresh copy has a new password; the same copy may have a rotated one
    let showing: string | undefined;
    effect(() => {
      const key = `${this.trackerId()}|${this.playerLogins()}`;
      this.version?.();
      const own = this.playerLogins();
      untracked(() => {
        if (key !== showing) {
          showing = key;
          this.password.set(null);
          this.ownUser.set(null);
          this.shown.set(false);
          this.error.set('');
          if (own) void this.load();
        } else if (this.password() !== null || this.ownUser() !== null) {
          void this.load(true);
        }
      });
    });
  }

  private async load(fresh = false): Promise<string | null> {
    if (!fresh && this.password()) return this.password();
    const trackerId = this.tracker().id;
    // One request per copy at a time: the first one for a player's own login makes it
    if (fresh || this.pending?.trackerId !== trackerId) {
      const request = { trackerId, reply: this.fetch() };
      this.pending = request;
      void request.reply.finally(() => {
        if (this.pending === request) this.pending = undefined;
      });
    }
    return this.pending!.reply;
  }

  private pending?: { trackerId: string | undefined; reply: Promise<string | null> };

  private async fetch(): Promise<string | null> {
    const trackerId = this.tracker().id;
    this.loading.set(true);
    this.error.set('');
    try {
      const access = await firstValueFrom(this.api.access(trackerId!));
      // Another copy is showing by now
      if (this.tracker().id !== trackerId) return null;
      this.ownUser.set(access.personal ? access.username : null);
      this.password.set(access.password);
      if (!access.password) this.error.set('This copy has no password.');
      return access.password;
    } catch (error) {
      if (this.tracker().id !== trackerId) return null;
      // Players get no server output; the session is looked up only here, as it starts the auth service
      this.error.set(!this.injector.get(SessionStore).canRun()
        ? (this.playerLogins() ? 'Your login could not be prepared. Try again in a minute.' : 'The password could not be loaded. Try again in a minute.')
        : errorMessage(error) ?? (this.playerLogins() ? 'Your login could not be prepared.' : 'The password could not be loaded.'));
      return null;
    } finally {
      if (this.tracker().id === trackerId) this.loading.set(false);
    }
  }

  protected async toggle(): Promise<void> {
    if (this.shown()) {
      this.shown.set(false);
      return;
    }
    if (await this.load()) this.shown.set(true);
  }

  protected async copyPassword(): Promise<void> {
    const password = await this.load();
    if (!password) return;
    if (this.clipboard.copy(password)) {
      this.copied.set(true);
      clearTimeout(this.timer);
      this.timer = setTimeout(() => this.copied.set(false), 1500);
    } else {
      this.shown.set(true);
      this.error.set('Copying is blocked here. Select the password and copy it yourself.');
    }
  }
}
