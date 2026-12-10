import { ChangeDetectionStrategy, Component, computed, input } from '@angular/core';
import { RouterLink, RouterLinkActive } from '@angular/router';
import { IconComponent } from '../../../../shared/ui/icon.component';
import { PageHeaderComponent } from '../../../../shared/ui/page-header.component';
import { DockerGuideComponent } from './docker-guide.component';
import { ProxmoxGuideComponent } from './proxmox-guide.component';
import { SecurityOnionGuideComponent } from './security-onion-guide.component';

export type GuideKind = 'docker' | 'proxmox' | 'security-onion';

/** How to set up a lab server of each kind, with the setup files to copy or download. */
@Component({
  selector: 'app-server-guide-page',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [RouterLink, RouterLinkActive, IconComponent, PageHeaderComponent, DockerGuideComponent, ProxmoxGuideComponent,
    SecurityOnionGuideComponent],
  template: `
    <div class="stack loose">
      <app-page-header title="Set up a server"
                       subtitle="Prepare a lab server for the event, then add it here. Everything on this page works offline.">
        <a class="btn ghost" routerLink="/admin/servers"><app-icon name="server" />Back to servers</a>
      </app-page-header>
      <nav class="tabs" aria-label="Server kind">
        <a class="tab" routerLink="/admin/servers/guide/docker" routerLinkActive="on" ariaCurrentWhenActive="page">
          <app-icon name="compose" size="sm" />Docker server</a>
        <a class="tab" routerLink="/admin/servers/guide/proxmox" routerLinkActive="on" ariaCurrentWhenActive="page">
          <app-icon name="layers" size="sm" />Proxmox server</a>
        <a class="tab" routerLink="/admin/servers/guide/security-onion" routerLinkActive="on" ariaCurrentWhenActive="page">
          <app-icon name="shield" size="sm" />Security Onion</a>
      </nav>
      @if (shown() === 'proxmox') {
        <app-proxmox-guide />
      } @else if (shown() === 'security-onion') {
        <app-security-onion-guide />
      } @else {
        <app-docker-guide />
      }
    </div>
  `,
  styles: `:host { display: block; } .tab { text-decoration: none; }`,
})
export class ServerGuidePage {
  /** From the route, /admin/servers/guide/:kind. */
  readonly kind = input<string>();
  protected readonly shown = computed<GuideKind>(() => {
    const kind = this.kind();
    return kind === 'proxmox' || kind === 'security-onion' ? kind : 'docker';
  });
}
