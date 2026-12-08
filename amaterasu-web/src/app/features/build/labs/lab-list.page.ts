import { ChangeDetectionStrategy, Component, computed, inject } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { RouterLink } from '@angular/router';
import { catchError, firstValueFrom, of } from 'rxjs';
import { LabType } from '../../../enums/lab-type.enum';
import { LabsStore } from '../../../core/stores/labs.store';
import { relativeTime } from '../../../core/time';
import { Lab } from '../../../models/lab/lab.model';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { EmptyStateComponent } from '../../../shared/ui/empty-state.component';
import { IconComponent } from '../../../shared/ui/icon.component';
import { SkeletonComponent } from '../../../shared/ui/skeleton.component';
import { StatusBadgeComponent } from '../../../shared/ui/status-badge.component';
import { LabBuilderService } from './lab-builder.service';
import { FitCell, ServerAvailability, fitCell } from '../../admin/servers/availability';
import { ServersService } from '../../admin/servers/servers.service';

/** One server an environment can or cannot start on, for the Runs on column. */
interface RunsOn {
  serverId: string;
  serverName: string;
  ready: boolean;
  cell: FitCell;
}

@Component({
  selector: 'app-lab-list',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [RouterLink, IconComponent, EmptyStateComponent, SkeletonComponent, StatusBadgeComponent],
  template: `
    <div class="page-head">
      <div>
        <h1 class="h1">Environments</h1>
        <p class="sub">Docker Compose and Proxmox VM environments that labs run. Only published ones can start.</p>
      </div>
      <a class="btn primary" routerLink="new"><app-icon name="plus" />New environment</a>
    </div>

    @if (labs.error()) {
      <div class="banner bad" role="alert"><app-icon name="alert" /><div class="grow">{{ labs.error() }}</div>
        <button type="button" class="btn sm" (click)="labs.load(true)">Try again</button></div>
    }

    <section class="card flush" aria-label="Environments">
      @if (labs.status() === 'idle' || (labs.loading() && !labs.labs().length)) {
        <app-skeleton variant="rows" [count]="4" label="Loading environments" />
      } @else if (!labs.labs().length) {
        <app-empty-state icon="layers" title="No environments yet"
                         message="Build one from a docker-compose.yml or from Proxmox VM templates, then pick it in a lab.">
          <a class="btn primary" routerLink="new"><app-icon name="plus" />New environment</a>
        </app-empty-state>
      } @else {
        <div class="table-wrap">
          <table class="t">
            <thead><tr><th>Environment</th><th>Type</th><th>Runs on</th><th>Version</th><th class="r">Team copies</th><th>Status</th><th>Updated</th><th class="r">Actions</th></tr></thead>
            <tbody>
              @for (lab of labs.labs(); track lab.id) {
                <tr>
                  <td>
                    <a class="name" [routerLink]="lab.id">{{ lab.name }}</a>
                    @if (lab.description) { <div class="small muted clamp">{{ lab.description }}</div> }
                  </td>
                  <td><span class="tag">{{ typeLabel(lab) }}</span></td>
                  <td>
                    @if (runsOn(); as byLab) {
                      <div class="row runs">
                        @for (server of byLab.get(lab.id!) ?? []; track server.serverId) {
                          <span class="chip" [class]="'s-' + server.cell.tone" [title]="server.serverName + ': ' + server.cell.detail">
                            <app-icon [name]="server.ready ? 'check' : 'close'" size="sm" />{{ server.serverName }}</span>
                        } @empty {
                          <span class="small muted">No {{ lab.labType === vm || lab.labType === mixed ? 'Proxmox node' : 'Docker host' }} yet</span>
                        }
                      </div>
                    } @else {
                      <span class="small dim">—</span>
                    }
                  </td>
                  <td class="mono small dim">{{ lab.version || 'none' }}</td>
                  <td class="r num">{{ lab.capacity ?? 'Any' }}</td>
                  <td>
                    <div class="row nowrap">
                      @if (lab.published) {
                        <app-status-badge tone="active" label="Published" />
                      } @else {
                        <app-status-badge tone="off" label="Draft" />
                      }
                      @if (!lab.ready) {
                        <span class="small muted nobreak" title="A Docker host has not accepted its compose file yet">Not checked</span>
                      }
                    </div>
                  </td>
                  <td class="dim small">{{ updated(lab) }}</td>
                  <td class="r">
                    <div class="row end nowrap">
                      <a class="btn sm" [routerLink]="lab.id"><app-icon name="edit" size="sm" />Edit</a>
                      <button type="button" class="btn sm danger" (click)="remove(lab)"><app-icon name="trash" size="sm" />Delete</button>
                    </div>
                  </td>
                </tr>
              }
            </tbody>
          </table>
        </div>
      }
    </section>
    <p class="small muted">New environments are drafts until you publish them. Compose labs can be published once the file passes docker compose config on a Docker host; the check runs every minute.</p>
  `,
  styles: `
    .name { font-weight: 500; color: var(--text); text-decoration: none; }
    .name:hover { text-decoration: underline; }
    .clamp { max-width: 420px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
    .nowrap { flex-wrap: nowrap; }
    .nobreak { white-space: nowrap; }
    .runs { gap: 6px; flex-wrap: wrap; }
    p { margin: 0; }
  `,
  host: { class: 'content' },
})
export class LabListPage {
  protected readonly labs = inject(LabsStore);
  private readonly api = inject(LabBuilderService);
  private readonly confirm = inject(ConfirmService);
  private readonly toast = inject(ToastService);
  protected readonly vm = LabType.VIRTUAL_MACHINE;
  protected readonly mixed = LabType.MIXED;

  /** What each server can run; null while loading or when it could not be read. */
  private readonly availability = toSignal(inject(ServersService).availability().pipe(catchError(() => of(null))),
    { initialValue: null as ServerAvailability[] | null });

  /** Per environment, the servers of its kind with whether it can start there; ready ones first. */
  protected readonly runsOn = computed(() => {
    const servers = this.availability();
    if (!servers) return null;
    const byLab = new Map<string, RunsOn[]>();
    for (const server of servers) {
      for (const fit of server.environments) {
        if (fit.fit === 'WRONG_TYPE') continue;
        const list = byLab.get(fit.labId) ?? [];
        list.push({ serverId: server.serverId, serverName: server.serverName, ready: fit.fit === 'READY' && !server.noNewLabs,
          cell: fitCell(fit, server) });
        byLab.set(fit.labId, list);
      }
    }
    for (const list of byLab.values()) {
      list.sort((a, b) => Number(b.ready) - Number(a.ready) || a.serverName.localeCompare(b.serverName));
    }
    return byLab;
  });

  constructor() {
    this.labs.load(true);
  }

  protected typeLabel(lab: Lab): string {
    return lab.labType === LabType.MIXED ? 'VMs and containers' : lab.labType === LabType.VIRTUAL_MACHINE ? 'Proxmox VM' : 'Docker Compose';
  }

  protected updated(lab: Lab): string {
    return relativeTime(lab.updatedAt);
  }

  protected async remove(lab: Lab): Promise<void> {
    const answer = await firstValueFrom(this.confirm.open({
      title: `Delete ${lab.name}?`,
      message: 'Labs that run it are left without an environment, and stopped copies are removed. '
        + 'While any copy is still deployed, it cannot be deleted.',
      confirmLabel: 'Delete environment',
      typeToConfirm: lab.name,
    }));
    if (answer !== 'confirm') {
      return;
    }
    try {
      await firstValueFrom(this.api.delete(lab.id!));
      this.labs.remove(lab.id!);
      this.toast.success(`${lab.name} deleted`);
    } catch (error) {
      this.toast.error(`${lab.name} could not be deleted.`, error);
    }
  }
}
