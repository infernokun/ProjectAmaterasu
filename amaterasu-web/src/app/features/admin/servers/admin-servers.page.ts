import { ChangeDetectionStrategy, Component, computed, DestroyRef, effect, inject, input, signal, untracked } from '@angular/core';
import { MatDialog } from '@angular/material/dialog';
import { firstValueFrom } from 'rxjs';
import { ServerType } from '../../../enums/server-type.enum';
import { relativeTime, formatDateTime } from '../../../core/time';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { DIALOG_DEFAULTS } from '../../../shared/ui/dialog';
import { EmptyStateComponent } from '../../../shared/ui/empty-state.component';
import { IconComponent } from '../../../shared/ui/icon.component';
import { SkeletonComponent } from '../../../shared/ui/skeleton.component';
import { StatusBadgeComponent } from '../../../shared/ui/status-badge.component';
import { RouterLink } from '@angular/router';
import { isDeployed } from '../../../core/lab-deployment';
import { AddServerData, AddServerDialogComponent } from './add-server-dialog';
import { EditServerData, EditServerDialogComponent } from './edit-server-dialog';
import { MoveLabData, MoveLabDialogComponent } from './move-lab-dialog';
import { Deployment, DockerImage, ServerSettings } from './servers.service';
import { address, agentLine, imageSize, osLine, sentence, serverHealth, serverKindLabel } from './server-health';
import { ServerCard, ServersStore } from './servers.store';
import { EnvironmentFitView, ServerAvailability, capacityLine, fitCell } from './availability';
import { ServerResourcesComponent } from './server-resources.component';
import { PreferencesStore } from '../../../core/theme/preferences.store';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { ENVIRONMENT_STATUS_META, environmentStatus } from '../../play/labs/environment-status';

/** Rows per page of a host's images. */
const IMAGES_PER_PAGE = 15;
const REFRESH_MS = 60_000;

@Component({
  selector: 'app-admin-servers',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [RouterLink, IconComponent, EmptyStateComponent, SkeletonComponent, StatusBadgeComponent, ServerResourcesComponent],
  providers: [ServersStore],
  templateUrl: './admin-servers.page.html',
  styles: `
    .srv { display: flex; flex-direction: column; gap: 12px; text-align: left; font: inherit; color: inherit; cursor: pointer; width: 100%; }
    .srv:hover { border-color: var(--border-2); }
    .srv .meter-row, .srv .full { width: 100%; }
    .detail-banner { padding: 16px 18px 0; }
    .fit-line { display: flex; align-items: center; gap: 6px; }
    .matrix td, .matrix th { white-space: nowrap; }
    .matrix .col { display: flex; flex-direction: column; align-items: flex-start; gap: 2px; border: 0; background: none;
      padding: 0; font: inherit; color: var(--text); cursor: pointer; text-align: left; }
    .matrix .col:hover .mono { text-decoration: underline; }
    .matrix .off { color: var(--off); }
    .name { font-weight: 500; color: var(--text); text-decoration: none; }
    .name:hover { text-decoration: underline; }
    .fold { display: flex; align-items: flex-start; gap: 8px; border: 0; background: none; padding: 0; font: inherit;
      color: var(--text); text-align: left; cursor: pointer; flex: 1; min-width: 0; }
    .fold > span { display: flex; flex-direction: column; gap: 2px; }
    .fold .h2 { margin: 0; }
    .fold:focus-visible { outline: 2px solid var(--focus); outline-offset: 2px; border-radius: var(--radius-sm); }
    .chev { margin-top: 4px; color: var(--text-3); transition: transform .15s; flex: none; }
    .chev.open { transform: rotate(90deg); }
    .sec { border-top: 1px solid var(--border); }
    .sec > summary { list-style: none; display: flex; align-items: center; gap: 8px; padding: 12px 18px; cursor: pointer; font-weight: 600; }
    .sec > summary::-webkit-details-marker { display: none; }
    .sec > summary:hover { background: var(--surface-2); }
    .sec > summary:focus-visible { outline: 2px solid var(--focus); outline-offset: -2px; }
    .sec > summary .chev { margin-top: 0; }
    .sec[open] > summary .chev { transform: rotate(90deg); }
    .sec .nav-count { margin-left: 0; }
    .images-bar { gap: 10px; align-items: center; padding: 12px 18px; }
    .images-bar .search { flex: 1 1 240px; max-width: 340px; margin: 0; }
    .grow { flex: 1; }
    .nowrap { flex-wrap: nowrap; }
  `,
  host: { class: 'content' },
})
export class AdminServersPage {
  protected readonly store = inject(ServersStore);
  private readonly dialog = inject(MatDialog);
  private readonly confirm = inject(ConfirmService);
  private readonly toast = inject(ToastService);

  protected readonly kindLabel = serverKindLabel;
  protected readonly imageSize = imageSize;
  protected readonly address = address;
  protected readonly sentence = sentence;
  protected readonly since = relativeTime;
  protected readonly at = formatDateTime;

  /** Ticks every few seconds so "last update" stays current. */
  private readonly now = signal(Date.now());

  protected readonly summary = computed(() => {
    const servers = this.store.servers();
    const docker = servers.filter(s => s.serverType === ServerType.DOCKER_HOST);
    const agents = docker.filter(s => s.dockerConnection === 'AGENT').length;
    const proxmox = servers.filter(s => s.serverType === ServerType.PROXMOX).length;
    const so = servers.filter(s => s.serverType === ServerType.SECURITY_ONION).length;
    const through = agents && agents < docker.length ? ` (${agents} through the agent)` : agents ? ' (through the agent)' : '';
    const kinds = [`${docker.length} Docker ${docker.length === 1 ? 'host' : 'hosts'}${through}`, `${proxmox} Proxmox ${proxmox === 1 ? 'node' : 'nodes'}`];
    if (so) kinds.push(`${so} Security Onion ${so === 1 ? 'node' : 'nodes'}`);
    return `${kinds.slice(0, -1).join(', ')} and ${kinds.at(-1)} · stats refresh every minute`;
  });

  protected readonly lastUpdate = computed(() => {
    const at = this.store.statsUpdatedAt();
    if (!at) {
      return 'no stats yet';
    }
    const seconds = Math.max(0, Math.round((this.now() - at) / 1000));
    return seconds < 60 ? `last update ${seconds}s ago` : `last update ${relativeTime(at, new Date(this.now())).toLowerCase()}`;
  });

  /** The selected server when it is an online Docker host, whose images are listed. */
  private readonly imagesHost = computed(() => {
    const card = this.store.selected();
    return card && card.server.serverType === ServerType.DOCKER_HOST && card.health.online ? card.server.id : null;
  });

  /** Image tag to the environments on this host that use it. */
  protected readonly imageUsers = computed(() => {
    const users = new Map<string, string[]>();
    for (const fit of this.store.selected()?.availability?.environments ?? []) {
      for (const image of [...(fit.images ?? []), ...(fit.missingImages ?? [])]) {
        users.set(image, [...(users.get(image) ?? []), fit.labName]);
      }
    }
    return users;
  });

  /** ?server= from the top bar search. */
  readonly serverParam = input<string>(undefined, { alias: 'server' });

  constructor() {
    effect(() => {
      this.store.selected()?.server?.id;
      untracked(() => {
        this.imageQuery.set('');
        this.imageIndex.set(0);
      });
    });
    this.store.load();
    this.store.loadAvailability();
    effect(() => {
      const serverId = this.serverParam();
      if (serverId) untracked(() => this.store.select(serverId));
    });
    effect(() => {
      const host = this.imagesHost();
      if (host) untracked(() => this.store.loadImages(host));
    });
    const refresh = setInterval(() => {
      this.store.load();
      this.store.loadAvailability();
    }, REFRESH_MS);
    const tick = setInterval(() => this.now.set(Date.now()), 5_000);
    inject(DestroyRef).onDestroy(() => {
      clearInterval(refresh);
      clearInterval(tick);
    });
  }

  protected readonly capacity = capacityLine;

  protected cell(fit: EnvironmentFitView, server: ServerAvailability) {
    return fitCell(fit, server);
  }

  protected readonly preferences = inject(PreferencesStore);
  protected readonly imageQuery = signal('');
  private readonly imageIndex = signal(0);

  /** One page of the selected host's images, filtered by name or by the environments using them. */
  protected readonly imagePage = computed(() => {
    const words = this.imageQuery().trim().toLowerCase();
    const all = (this.store.images() ?? []).filter(image => !words
      || `${this.imageName(image)} ${this.usedBy(image)}`.toLowerCase().includes(words));
    const pages = Math.max(1, Math.ceil(all.length / IMAGES_PER_PAGE));
    const index = Math.min(this.imageIndex(), pages - 1);
    const items = all.slice(index * IMAGES_PER_PAGE, (index + 1) * IMAGES_PER_PAGE);
    return { items, index, pages, total: all.length, from: all.length ? index * IMAGES_PER_PAGE + 1 : 0, to: index * IMAGES_PER_PAGE + items.length };
  });

  /** The folded table in one line: how many environments can start somewhere. */
  protected readonly matrixSummary = computed(() => {
    const rows = this.store.matrix();
    const ready = rows.filter(row => row.cells.some(entry => entry.fit.fit === 'READY')).length;
    return rows.length ? `${ready} of ${rows.length} environments can start on at least one server` : 'No environments yet';
  });

  protected setImageQuery(query: string): void {
    this.imageQuery.set(query);
    this.imageIndex.set(0);
  }

  protected pageImages(step: number): void {
    this.imageIndex.set(Math.max(0, this.imagePage().index + step));
  }

  protected agentLine(card: ServerCard): string {
    return agentLine(card.server);
  }

  /** The first and last bytes of the agent's certificate fingerprint, to compare with its log. */
  protected fingerprint(card: ServerCard): string {
    const fp = card.server.stats?.tlsFingerprint;
    return fp ? `${fp.slice(0, 11)}…${fp.slice(-8)}` : '';
  }

  protected imageName(image: DockerImage): string {
    return image.repoTags.length ? image.repoTags.join(', ') : `untagged ${image.id.replace('sha256:', '').slice(0, 12)}`;
  }

  protected usedBy(image: DockerImage): string {
    const users = image.repoTags.flatMap(tag => this.imageUsers().get(tag) ?? []);
    return [...new Set(users)].join(', ');
  }

  protected columnNote(server: ServerAvailability): string {
    if (!server.online) return 'Offline';
    if (server.noNewLabs) return 'No new labs';
    return server.serverType === ServerType.PROXMOX ? 'Proxmox' : 'Docker';
  }

  protected unitColumn(card: ServerCard): string {
    return card.server.serverType === ServerType.PROXMOX ? 'VMs and bridge' : 'Containers';
  }

  protected securityOnion(card: ServerCard): boolean {
    return card.server.serverType === ServerType.SECURITY_ONION;
  }

  protected deleteNote(card: ServerCard): string {
    const count = card.deployments.length;
    return count ? `Move or stop its ${count} team ${count === 1 ? 'lab' : 'labs'} first` : `Delete ${card.server.name}`;
  }

  protected osLine(card: ServerCard): string {
    return osLine(card.server);
  }

  protected addServer(): void {
    const data: AddServerData = {
      validate: server => this.store.validate(server),
      add: async server => {
        const added = await this.store.add(server);
        this.toast.success(`${added.name} added. Its stats arrive within a minute.`);
      },
    };
    this.dialog.open(AddServerDialogComponent, { ...DIALOG_DEFAULTS, width: '520px', data });
  }

  /** The same status the Labs list and lab page show. */
  protected envMeta(deployment: Deployment) {
    return ENVIRONMENT_STATUS_META[deployment.environment ?? environmentStatus(new LabTracker({ labStatus: deployment.status }))];
  }

  protected deployed(deployment: Deployment): boolean {
    return isDeployed(deployment.status);
  }

  protected async edit(card: ServerCard): Promise<void> {
    let settings: ServerSettings;
    try {
      settings = await this.store.settings(card.server.id);
    } catch (error) {
      this.toast.error(`${card.server.name} could not be opened for editing.`, error);
      return;
    }
    const data: EditServerData = {
      settings,
      otherNames: this.store.servers().filter(server => server.id !== card.server.id).map(server => server.name),
      validate: edit => this.store.validateEdit(card.server.id, edit),
      save: async edit => {
        const saved = await this.store.update(card.server.id, edit);
        this.toast.success(`${saved.name} saved`);
      },
    };
    this.dialog.open(EditServerDialogComponent, { ...DIALOG_DEFAULTS, width: '520px', data });
  }

  protected move(card: ServerCard, deployment: Deployment): void {
    const data: MoveLabData = {
      deployment,
      from: card.server,
      targets: this.store.servers()
        .filter(server => server.id !== card.server.id && server.serverType === card.server.serverType)
        .sort((a, b) => a.name.localeCompare(b.name)),
      move: async (serverId, startFresh) => {
        await this.store.moveLab(deployment.id, serverId, startFresh);
        const target = this.store.servers().find(server => server.id === serverId)?.name ?? 'the new server';
        this.toast.success(startFresh
          ? `${deployment.teamName}'s ${deployment.labName} started fresh on ${target}`
          : `${deployment.teamName}'s ${deployment.labName} will start on ${target}`);
      },
    };
    this.dialog.open(MoveLabDialogComponent, { ...DIALOG_DEFAULTS, width: '520px', data });
  }

  protected readonly togglingNewLabs = signal(false);

  /** Stop new labs here, or allow them again. Labs already on the server are not touched. */
  protected async toggleNewLabs(card: ServerCard): Promise<void> {
    const allowed = card.server.noNewLabs;
    this.togglingNewLabs.set(true);
    try {
      const saved = await this.store.setNewLabs(card.server.id, allowed);
      this.toast.success(allowed ? `New labs can start on ${saved.name} again` : `No new labs start on ${saved.name}. Labs already there keep running.`);
    } catch (error) {
      this.toast.error(`${card.server.name} could not be changed.`, error);
    } finally {
      this.togglingNewLabs.set(false);
    }
  }

  protected async check(card: ServerCard): Promise<void> {
    try {
      const checked = await this.store.check(card.server.id);
      this.store.loadAvailability();
      if (checked.serverType === ServerType.DOCKER_HOST && serverHealth(checked).online) {
        this.store.loadImages(checked.id);
      }
      const health = serverHealth(checked);
      if (health.online) {
        this.toast.success(`${checked.name} answered`);
      } else {
        const reason = checked.stats?.warning;
        this.toast.show(reason ? `${checked.name}: ${sentence(reason)}` : `${checked.name} did not answer`, 'bad');
      }
    } catch (error) {
      this.toast.error(`${card.server.name} could not be checked.`, error);
    }
  }

  protected async remove(card: ServerCard): Promise<void> {
    const { server } = card;
    const answer = await firstValueFrom(this.confirm.open({
      title: `Delete ${server.name}?`,
      message: this.securityOnion(card)
        ? 'Amaterasu stops loading and removing lab datasets here; whatever is loaded now stays on the node. The stored token is deleted.'
        : 'Teams can no longer start labs here. Stopped labs that last ran on it start fresh on another server. '
          + 'The stored credentials are deleted.',
      confirmLabel: 'Delete server',
      typeToConfirm: server.name,
    }));
    if (answer !== 'confirm') {
      return;
    }
    try {
      await this.store.remove(server.id);
      this.toast.success(`${server.name} deleted`);
    } catch (error) {
      this.toast.error(`${server.name} could not be deleted.`, error);
      this.store.load();
    }
  }
}
