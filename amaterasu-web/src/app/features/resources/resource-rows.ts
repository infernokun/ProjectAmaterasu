import { ChangeDetectionStrategy, Component, computed, input } from '@angular/core';
import { IconComponent } from '../../shared/ui/icon.component';
import { StatusBadgeComponent } from '../../shared/ui/status-badge.component';
import { ENVIRONMENT_STATUS_META } from '../play/labs/environment-status';
import { ResourceContainer, ResourceCopy, ResourceVm } from './resources.models';
import { bytes, cores, duration, healthTone, level, share, unitCount, unitTone } from './resources.format';

/** A small meter and "used / limit", in cores or bytes. Without a limit only the figure shows. */
@Component({
  selector: 'app-usage-meter',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <span class="bar" [class]="tone()" aria-hidden="true"><span [style.width.%]="pct() ?? 0"></span></span>
    <span class="num">{{ text() }}</span>
  `,
  styles: `
    :host { display: inline-flex; align-items: center; gap: 8px; min-width: 0; font-size: 12.5px; white-space: nowrap; }
    .bar { flex: 0 0 48px; height: 5px; }
    .num { color: var(--text-2); }
  `,
})
export class UsageMeterComponent {
  readonly used = input<number | null>(null);
  readonly limit = input<number | null>(null);
  readonly kind = input<'cpu' | 'memory'>('cpu');

  protected readonly pct = computed(() => share(this.used(), this.limit()));
  protected readonly tone = computed(() => `bar ${level(this.pct())}`);
  protected readonly text = computed(() => {
    const show = this.kind() === 'cpu' ? cores : bytes;
    const limit = this.limit();
    const used = show(this.used());
    if (!limit) return this.kind() === 'cpu' && this.used() != null ? `${used} cores` : used;
    return this.kind() === 'cpu' ? `${used} / ${show(limit)} cores` : `${used} / ${show(limit)}`;
  });
}

/** Containers and VMs as compact tables, each scrolling inside its own box on a narrow screen. */
@Component({
  selector: 'app-unit-tables',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [StatusBadgeComponent, UsageMeterComponent],
  template: `
    @if (vms().length) {
      <div class="table-wrap" tabindex="0" role="region" [attr.aria-label]="'VMs of ' + label()">
        <table class="t units">
          <thead><tr><th scope="col">VM</th><th scope="col" class="r">VMID</th><th scope="col">Node</th><th scope="col">State</th>
            <th scope="col">CPU</th><th scope="col">Memory</th><th scope="col" class="r">Uptime</th></tr></thead>
          <tbody>
            @for (vm of vms(); track vm.vmid) {
              <tr>
                <th scope="row" class="name">{{ vm.name || 'VM ' + vm.vmid }}@if (vm.template) {<span class="tag">Template</span>}</th>
                <td class="r num mono">{{ vm.vmid }}</td>
                <td class="mono small">{{ vm.node || '—' }}</td>
                <td><app-status-badge [tone]="tone(vm.status)" [label]="vm.status || 'unknown'" /></td>
                <td><app-usage-meter kind="cpu" [used]="vm.cpuCores" [limit]="vm.cpuLimitCores" /></td>
                <td><app-usage-meter kind="memory" [used]="vm.memoryBytes" [limit]="vm.memoryLimitBytes" /></td>
                <td class="r num small">{{ fmt.duration(vm.uptimeSeconds) }}</td>
              </tr>
            }
          </tbody>
        </table>
      </div>
    }
    @if (containers().length) {
      <div class="table-wrap" tabindex="0" role="region" [attr.aria-label]="'Containers of ' + label()">
        <table class="t units">
          <thead><tr><th scope="col">{{ showProject() ? 'Container' : 'Service' }}</th><th scope="col">State</th><th scope="col">Health</th>
            <th scope="col">CPU</th><th scope="col">Memory</th></tr></thead>
          <tbody>
            @for (container of containers(); track container.id ?? container.name) {
              <tr>
                <th scope="row" class="name" [title]="where(container)">
                  {{ showProject() ? container.name : (container.service || container.name) }}
                  @if (showProject() && container.project) {<span class="small muted">{{ container.project }}</span>}
                </th>
                <td><app-status-badge [tone]="tone(container.state)" [label]="container.state" /></td>
                <td>@if (container.health) {<app-status-badge [tone]="health(container.health)" [label]="container.health" />} @else {<span class="dim">—</span>}</td>
                <td><app-usage-meter kind="cpu" [used]="container.cpuCores" [limit]="container.cpuLimitCores" /></td>
                <td><app-usage-meter kind="memory" [used]="container.memoryBytes" [limit]="container.memoryLimitBytes" /></td>
              </tr>
            }
          </tbody>
        </table>
      </div>
    }
  `,
  styles: `
    :host { display: flex; flex-direction: column; gap: 8px; min-width: 0; }
    .units th, .units td { padding-top: 6px; padding-bottom: 6px; white-space: nowrap; }
    .units .name { font-weight: 500; }
    .units .name .small, .units .name .tag { margin-left: 8px; }
  `,
})
export class UnitTablesComponent {
  readonly containers = input<ResourceContainer[]>([]);
  readonly vms = input<ResourceVm[]>([]);
  /** Names the tables for screen readers: "Night Owls", "what no copy owns". */
  readonly label = input('this copy');
  /** Containers that are no copy's: show the container and its Compose project. */
  readonly showProject = input(false);

  protected readonly fmt = { duration };
  protected readonly tone = unitTone;
  protected readonly health = healthTone;

  /** The hover text: container name, image and addresses. */
  protected where(container: ResourceContainer): string {
    return [container.name, container.image, container.ipAddresses.join(', ')].filter(Boolean).join(' · ');
  }
}

/**
 * One copy in one line: who, where, its state, how many containers or VMs and what they use. Collapsed by default;
 * opening it lists each container or VM.
 */
@Component({
  selector: 'app-copy-row',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent, StatusBadgeComponent, UsageMeterComponent, UnitTablesComponent],
  template: `
    @let c = copy();
    <details class="rrow">
      <summary>
        <app-icon name="chevronRight" size="sm" class="chev" />
        <span class="who">
          <span class="label">{{ c.label }}</span>
          @if (showServer() && servers()) {<span class="small muted mono">{{ servers() }}</span>}
        </span>
        <app-status-badge class="state" [tone]="meta().tone" [label]="meta().label" />
        <span class="units small dim">{{ units() }}</span>
        <app-usage-meter class="m" kind="cpu" [used]="c.usage.running ? c.usage.cpuCores : null" [limit]="c.usage.cpuLimitCores || null" />
        <app-usage-meter class="m" kind="memory" [used]="c.usage.running ? c.usage.memoryBytes : null" [limit]="c.usage.memoryLimitBytes || null" />
      </summary>
      <div class="body">
        @if (c.note) {<p class="small muted note">{{ c.note }}</p>}
        @if (c.containers.length || c.vms.length) {
          <app-unit-tables [containers]="c.containers" [vms]="c.vms" [label]="c.label" />
        } @else {
          <p class="small muted note">{{ c.status === 'NOT_RUNNING' ? 'Not deployed.' : 'No containers or VMs reported.' }}</p>
        }
      </div>
    </details>
  `,
  styles: `
    :host { display: block; border-bottom: 1px solid var(--border); }
    :host(:last-child) { border-bottom: 0; }
    summary { list-style: none; display: flex; flex-wrap: wrap; align-items: center; gap: 6px 14px; cursor: pointer;
      padding: 9px var(--pad-card); }
    summary::-webkit-details-marker { display: none; }
    summary:hover { background: var(--surface-2); }
    summary:focus-visible { outline: 2px solid var(--focus); outline-offset: -2px; }
    .chev { color: var(--text-3); flex: none; }
    details[open] > summary .chev { rotate: 90deg; }
    @media (prefers-reduced-motion: no-preference) { .chev { transition: rotate .15s; } }
    .who { flex: 2 1 12rem; min-width: 0; display: flex; flex-wrap: wrap; align-items: baseline; gap: 2px 8px; }
    .label { font-weight: 500; overflow-wrap: anywhere; }
    .state { flex: none; }
    .units { flex: 0 0 9.5rem; }
    .m { flex: 1 1 9rem; }
    .body { padding: 0 var(--pad-card) 12px calc(var(--pad-card) + 22px); display: flex; flex-direction: column; gap: 8px; }
    .note { margin: 0; }
  `,
})
export class CopyRowComponent {
  readonly copy = input.required<ResourceCopy>();
  /** The lab's tab shows where each copy runs; a server's page does not need to. */
  readonly showServer = input(true);

  protected readonly meta = computed(() => ENVIRONMENT_STATUS_META[this.copy().status] ?? ENVIRONMENT_STATUS_META.NOT_RUNNING);
  protected readonly units = computed(() => unitCount(this.copy().containers.length, this.copy().vms.length));
  protected readonly servers = computed(() => [this.copy().server, this.copy().dockerServer].filter(Boolean).join(' + '));
}
