import { ChangeDetectionStrategy, Component, computed, inject, signal } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { EmptyStateComponent } from '../../../../shared/ui/empty-state.component';
import { IconComponent } from '../../../../shared/ui/icon.component';
import { SkeletonComponent } from '../../../../shared/ui/skeleton.component';
import { CopyRowComponent, UsageMeterComponent } from '../../../resources/resource-rows';
import { resourcePoller } from '../../../resources/resource-poller';
import { LabResources } from '../../../resources/resources.models';
import { copyNeedText, moreCopiesText } from '../copy-estimate';
import { LabManageApi } from './lab-manage-api.service';
import { ManageActions } from './manage-actions.service';

/**
 * What the lab's copies use now: one line for the lab, then one row per copy that opens to its containers or VMs.
 * Refreshes every 15 s while this tab is open and the page is visible.
 */
@Component({
  selector: 'app-manage-resources',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [EmptyStateComponent, IconComponent, SkeletonComponent, CopyRowComponent, UsageMeterComponent],
  template: `
    <section class="card flush" aria-labelledby="res-h">
      <div class="card-head strip">
        <h3 class="h3 visually-hidden" id="res-h">Resources</h3>
        @if (view(); as v) {
          <span class="fig"><strong class="num">{{ v.summary.running }}</strong> running
            · <strong class="num">{{ v.summary.paused }}</strong> paused
            @if (v.summary.copies - v.summary.running - v.summary.paused > 0) { · <span class="num">{{ v.summary.copies - v.summary.running - v.summary.paused }}</span> other }</span>
          <span class="fig dim">{{ units() }}</span>
          <span class="fig"><span class="muted">CPU</span>
            <app-usage-meter kind="cpu" [used]="v.summary.usage.cpuCores" [limit]="v.summary.usage.cpuLimitCores || null" /></span>
          <span class="fig"><span class="muted">Memory</span>
            <app-usage-meter kind="memory" [used]="v.summary.usage.memoryBytes" [limit]="v.summary.usage.memoryLimitBytes || null" /></span>
          @if (more(); as text) {<span class="fig capacity"><strong>{{ text }}</strong></span>}
          @if (need(); as text) {<span class="fig dim">{{ text }}</span>}
        }
        <span class="grow"></span>
        <span class="small muted" aria-live="polite">{{ poller.ago() }}</span>
        <button type="button" class="btn sm" [disabled]="poller.loading()" (click)="poller.refresh()">
          <app-icon [name]="poller.loading() ? 'spinner' : 'refresh'" size="sm" [spin]="poller.loading()" />Refresh</button>
      </div>
      @if (view(); as v) {
        @for (server of notes(); track server.serverId) {
          <p class="small reach" [class.bad]="!server.reachable"><app-icon name="alert" size="sm" />
            <span><span class="mono">{{ server.serverName }}</span>: {{ server.note || (server.reachable ? 'no usage' : 'did not answer') }}</span></p>
        }
        @if (poller.error(); as error) {<p class="small reach bad" role="alert"><app-icon name="alert" size="sm" />{{ error }}</p>}
        @for (copy of v.copies; track copy.trackerId) {
          <app-copy-row [copy]="copy" />
        } @empty {
          <app-empty-state icon="layers" title="No copies yet" message="Copies show here once the lab's environment starts." />
        }
      } @else if (poller.error(); as error) {
        <app-empty-state icon="alert" title="Resources could not be loaded" [message]="error" />
      } @else {
        <app-skeleton variant="rows" [count]="3" label="Reading what the copies use" />
      }
    </section>
  `,
  styles: `
    :host { display: block; }
    .strip { gap: 8px 18px; justify-content: flex-start; }
    .fig { display: inline-flex; align-items: center; gap: 8px; font-size: 13px; white-space: nowrap; }
    .reach { display: flex; align-items: center; gap: 8px; margin: 0; padding: 8px var(--pad-card); border-bottom: 1px solid var(--border);
      color: var(--text-2); background: var(--surface-2); }
    .reach.bad { color: var(--bad); }
  `,
})
export class ManageResourcesComponent {
  private readonly api = inject(LabManageApi);
  private readonly actions = inject(ManageActions);

  protected readonly view = signal<LabResources | null>(null);
  protected readonly poller = resourcePoller(() => this.load(), computed(() => this.actions.tab() === 'resources' && !!this.actions.labId()));
  /** Servers that could not give usage, once each. */
  protected readonly notes = computed(() => (this.view()?.servers ?? []).filter(server => !server.reachable || !server.usage));
  /** "About 4 more copies fit", from the servers' last figures. */
  protected readonly more = computed(() => moreCopiesText(this.view()?.capacity));
  /** "Each copy: 1.5 GB, 2 cores". */
  protected readonly need = computed(() => copyNeedText(this.view()?.capacity));
  protected readonly units = computed(() => {
    const usage = this.view()?.summary.usage;
    if (!usage) return '';
    const parts = [`${usage.containers} ${usage.containers === 1 ? 'container' : 'containers'}`];
    if (usage.vms) parts.unshift(`${usage.vms} ${usage.vms === 1 ? 'VM' : 'VMs'}`);
    return parts.join(' · ');
  });

  private async load(): Promise<void> {
    const id = this.actions.labId();
    const view = await firstValueFrom(this.api.resources(id));
    if (id === this.actions.labId()) this.view.set(view);
  }
}
