import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { IconComponent } from '../../../shared/ui/icon.component';
import { SkeletonComponent } from '../../../shared/ui/skeleton.component';
import { CopyRowComponent, UnitTablesComponent, UsageMeterComponent } from '../../resources/resource-rows';
import { resourcePoller } from '../../resources/resource-poller';
import { ServerResources } from '../../resources/resources.models';
import { unitCount } from '../../resources/resources.format';
import { Server, ServersService } from './servers.service';

/**
 * What the labs on one server use: a line with their share of the host, the labs folded to their copies and those
 * to their containers or VMs, and what runs there that no copy owns. Refreshes every 15 s while shown and visible.
 */
@Component({
  selector: 'app-server-resources',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent, SkeletonComponent, CopyRowComponent, UnitTablesComponent, UsageMeterComponent],
  template: `
    <div class="strip">
      @if (view(); as v) {
        <span class="fig"><strong class="num">{{ v.labs.length }}</strong> {{ v.labs.length === 1 ? 'lab' : 'labs' }}
          · <strong class="num">{{ v.summary.copies }}</strong> {{ v.summary.copies === 1 ? 'copy' : 'copies' }}
          · <span class="dim">{{ units() }}</span></span>
        <span class="fig" title="What the labs' containers or VMs use, of the host's CPUs"><span class="muted">Labs' CPU</span>
          <app-usage-meter kind="cpu" [used]="v.summary.usage.cpuCores" [limit]="v.host?.cpus || null" /></span>
        <span class="fig" title="What the labs' containers or VMs use, of the host's memory"><span class="muted">Memory</span>
          <app-usage-meter kind="memory" [used]="v.summary.usage.memoryBytes" [limit]="v.host?.memoryBytes || null" /></span>
      }
      <span class="grow"></span>
      <span class="small muted" aria-live="polite">{{ poller.ago() }}</span>
      <button type="button" class="btn sm" [disabled]="poller.loading()" (click)="poller.refresh()">
        <app-icon [name]="poller.loading() ? 'spinner' : 'refresh'" size="sm" [spin]="poller.loading()" />Refresh</button>
    </div>
    @if (poller.error(); as error) {<p class="small reach bad" role="alert"><app-icon name="alert" size="sm" />{{ error }}</p>}
    @if (view(); as v) {
      @if (!v.reach.reachable || !v.reach.usage) {
        @if (v.reach.note) {<p class="small reach" [class.bad]="!v.reach.reachable"><app-icon name="alert" size="sm" />{{ v.reach.note }}</p>}
      }
      <details class="sec" open>
        <summary><app-icon name="chevronRight" size="sm" class="chev" /><span class="title">Labs on this server</span>
          <span class="nav-count">{{ v.labs.length }}</span></summary>
        @for (lab of v.labs; track lab.labId ?? lab.labName) {
          <details class="lab">
            <summary>
              <app-icon name="chevronRight" size="sm" class="chev" />
              <span class="who">{{ lab.labName }}</span>
              <span class="small dim count">{{ lab.copies.length }} {{ lab.copies.length === 1 ? 'copy' : 'copies' }} · {{ unitText(lab.usage.containers, lab.usage.vms) }}</span>
              <app-usage-meter class="m" kind="cpu" [used]="lab.usage.running ? lab.usage.cpuCores : null" [limit]="lab.usage.cpuLimitCores || null" />
              <app-usage-meter class="m" kind="memory" [used]="lab.usage.running ? lab.usage.memoryBytes : null" [limit]="lab.usage.memoryLimitBytes || null" />
            </summary>
            <div class="copies">
              @for (copy of lab.copies; track copy.trackerId) {
                <app-copy-row [copy]="copy" [showServer]="false" />
              }
            </div>
          </details>
        } @empty {
          <p class="small muted none">No lab copies are deployed here.</p>
        }
      </details>
      <details class="sec">
        <summary><app-icon name="chevronRight" size="sm" class="chev" /><span class="title">Not from Amaterasu</span>
          <span class="nav-count">{{ v.othersListed ? v.otherContainers.length + v.otherVms.length : '?' }}</span>
          @if (v.templates.length) {<span class="small muted">· {{ v.templates.length }} {{ v.templates.length === 1 ? 'template' : 'templates' }}</span>}</summary>
        <div class="others">
          @if (!v.othersListed && v.serverType === 'DOCKER_HOST') {
            <p class="small muted none">{{ v.reach.reachable ? 'Listing them needs agent 0.2.0+.' : 'The host did not answer.' }}</p>
          } @else if (!v.otherContainers.length && !v.otherVms.length) {
            <p class="small muted none">Nothing else runs here.</p>
          } @else {
            <app-unit-tables [containers]="v.otherContainers" [vms]="v.otherVms" [showProject]="true" label="what no copy owns" />
          }
          @if (v.templates.length) {
            <details class="tpl">
              <summary><app-icon name="chevronRight" size="sm" class="chev" />Templates <span class="nav-count">{{ v.templates.length }}</span></summary>
              <app-unit-tables [vms]="v.templates" label="the node's templates" />
            </details>
          }
        </div>
      </details>
    } @else if (!poller.error()) {
      <div class="card-body"><app-skeleton variant="rows" [count]="2" label="Reading what the labs here use" /></div>
    }
  `,
  styles: `
    :host { display: block; }
    .strip { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 18px; padding: 12px 18px; }
    .fig { display: inline-flex; align-items: center; gap: 8px; font-size: 13px; white-space: nowrap; }
    .reach { display: flex; align-items: center; gap: 8px; margin: 0; padding: 8px 18px; border-top: 1px solid var(--border);
      color: var(--text-2); background: var(--surface-2); }
    .reach.bad { color: var(--bad); }
    summary { list-style: none; display: flex; flex-wrap: wrap; align-items: center; gap: 6px 12px; cursor: pointer; }
    summary::-webkit-details-marker { display: none; }
    summary:focus-visible { outline: 2px solid var(--focus); outline-offset: -2px; }
    .chev { color: var(--text-3); flex: none; }
    details[open] > summary .chev { rotate: 90deg; }
    @media (prefers-reduced-motion: no-preference) { .chev { transition: rotate .15s; } }
    .sec { border-top: 1px solid var(--border); }
    .sec > summary { padding: 12px 18px; font-weight: 600; }
    .sec > summary:hover, .lab > summary:hover, .tpl > summary:hover { background: var(--surface-2); }
    .lab { border-top: 1px solid var(--border); }
    .lab > summary { padding: 9px 18px 9px 30px; }
    .lab .who { flex: 2 1 12rem; min-width: 0; font-weight: 500; overflow-wrap: anywhere; }
    .lab .count { flex: 0 0 11rem; }
    .lab .m { flex: 1 1 9rem; }
    .copies { padding-left: 22px; border-top: 1px solid var(--border); }
    .others { padding: 0 18px 12px; display: flex; flex-direction: column; gap: 8px; }
    .tpl > summary { padding: 6px 0; font-weight: 500; }
    .none { margin: 0; padding: 0 18px 12px; }
    .others .none { padding: 0; }
  `,
})
export class ServerResourcesComponent {
  private readonly api = inject(ServersService);

  readonly server = input.required<Server>();
  /** False while the panel is out of view, which pauses refreshing. */
  readonly active = input(true);

  protected readonly view = signal<ServerResources | null>(null);
  /** A new server object with the same id (the page reloads its list) is the same server. */
  private readonly serverId = computed(() => this.server().id);
  /** The last answer per server, shown at once when switching back. */
  private readonly seen = new Map<string, ServerResources>();
  protected readonly poller = resourcePoller(() => this.load(), computed(() => this.active()));
  protected readonly units = computed(() => {
    const usage = this.view()?.summary.usage;
    return usage ? unitCount(usage.containers, usage.vms) : '';
  });
  protected readonly unitText = unitCount;

  constructor() {
    effect(() => {
      const id = this.serverId();
      untracked(() => {
        this.view.set(this.seen.get(id) ?? null);
        this.poller.refresh();
      });
    });
  }

  private async load(): Promise<void> {
    const id = this.serverId();
    const view = await firstValueFrom(this.api.resources(id));
    this.seen.set(id, view);
    if (id === this.serverId()) this.view.set(view);
  }
}
