import { ChangeDetectionStrategy, Component, computed, effect, inject, input, output, signal, untracked } from '@angular/core';
import { Router, RouterLink } from '@angular/router';
import { catchError, firstValueFrom, of } from 'rxjs';
import { toSignal } from '@angular/core/rxjs-interop';
import { LabType } from '../../../enums/lab-type.enum';
import { CrumbsService } from '../../../core/crumbs.service';
import { relativeTime } from '../../../core/time';
import { ThemeStore } from '../../../core/theme/theme.store';
import { CodeModel, MonacoEditorComponent } from '../../../components/common/monaco-editor/monaco-editor.component';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { IconComponent } from '../../../shared/ui/icon.component';
import { SkeletonComponent } from '../../../shared/ui/skeleton.component';
import { address, serverHealth, serverKindLabel } from '../../admin/servers/server-health';
import { Server, ServersService } from '../../admin/servers/servers.service';
import { fitCell } from '../../admin/servers/availability';
import { BuilderType, LabBuilderStore, MAX_EXTENSIONS, MAX_LIMIT_MINUTES, MAX_SPEC_CPU_CORES, MAX_SPEC_MEMORY_GB, limitValue,
  specValue } from './lab-builder.store';
import { CatalogLab, CopyLifetimeLimits, CopySpec } from './lab-builder.service';
import { LeavesEdits } from '../../play/labs/edit/leave-edit.guard';

interface Step {
  label: string;
  state: 'done' | 'now' | '';
}

@Component({
  selector: 'app-lab-builder',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [RouterLink, IconComponent, SkeletonComponent, MonacoEditorComponent],
  providers: [LabBuilderStore],
  templateUrl: './lab-builder.page.html',
  styleUrl: './lab-builder.page.scss',
  host: { '[class.content]': '!embedded()', '(window:beforeunload)': 'beforeUnload($event)' },
})
export class LabBuilderPage implements LeavesEdits {
  protected readonly store = inject(LabBuilderStore);
  private readonly theme = inject(ThemeStore);
  private readonly router = inject(Router);
  private readonly crumbs = inject(CrumbsService);
  private readonly confirm = inject(ConfirmService);
  private readonly toast = inject(ToastService);

  /** From the route; absent for a new lab. */
  readonly labId = input<string>();
  /** Inside the New Lab flow: no breadcrumb or navigation; saving reports the environment instead. */
  readonly embedded = input(false);
  /** Whether the lab using it runs one shared copy; null when not known, as on the environment's own page. */
  readonly sharedCopy = input<boolean | null>(null);
  /** Set once the edits were discarded on purpose, so leaving does not ask again. */
  private leaving = false;
  readonly saved = output<CatalogLab>();
  readonly cancelled = output<void>();

  protected readonly types = LabType;
  protected readonly address = address;
  protected readonly editorTheme = computed(() => (this.theme.theme() === 'light' ? 'vs' : 'vs-dark'));
  protected readonly codeModel = computed<CodeModel>(() => ({ language: 'yaml', uri: 'docker-compose.yml', value: this.store.compose() }));

  protected readonly title = computed(() => this.store.name().trim() || (this.store.labId() ? 'Untitled environment' : 'New environment'));
  /** Null while loading, false when it could not be read (only admins may). */
  private readonly availability = toSignal(inject(ServersService).availability().pipe(catchError(() => of(false as const))),
    { initialValue: null });
  /** This environment on every server of its kind, ready ones first; null while loading, false when unknown. */
  protected readonly runsOn = computed(() => {
    const servers = this.availability();
    const labId = this.store.labId();
    if (!servers) return servers;
    return servers.flatMap(server => server.environments
      .filter(fit => fit.labId === labId && fit.fit !== 'WRONG_TYPE')
      .map(fit => ({ serverId: server.serverId, serverName: server.serverName, ready: fit.fit === 'READY' && !server.noNewLabs,
        cell: fitCell(fit, server), missingImages: fit.fit === 'MISSING_IMAGES' ? fit.missingImages ?? [] : [] })))
      .sort((a, b) => Number(b.ready) - Number(a.ready) || a.serverName.localeCompare(b.serverName));
  });
  protected readonly serverName = computed(() => this.store.server()?.name ?? 'a server');

  protected readonly statusTag = computed(() => {
    const original = this.store.original();
    if (!original) {
      return 'New';
    }
    return original.published ? 'Published' : 'Draft';
  });

  /** The dataset field was left once, so its problem shows. */
  protected readonly datasetTouched = signal(false);

  protected readonly saveHint = computed(() => {
    if (this.store.datasetProblem()) {
      return 'Fix the Security Onion dataset name first';
    }
    if (!this.store.canSave()) {
      return `Fill in the basics and the ${this.store.sourceName()} first`;
    }
    return this.store.dirty() || !this.store.labId() ? '' : 'Nothing changed since the last save';
  });

  protected readonly savedNote = computed(() => {
    if (this.store.saving()) {
      return 'Saving';
    }
    if (this.store.dirty()) {
      return 'Unsaved changes';
    }
    const savedAt = this.store.savedAt();
    if (savedAt) {
      return `Saved ${relativeTime(savedAt).toLowerCase()}`;
    }
    return this.store.original() ? `Last changed ${relativeTime(this.store.original()!.updatedAt).toLowerCase()}` : 'Not saved yet';
  });

  protected readonly steps = computed<Step[]>(() => {
    const done = [
      !!this.store.name().trim() && this.store.capacity() >= 1,
      this.store.sourceReady(),
      this.store.validated(),
      this.store.published() && !this.store.dirty(),
    ];
    const labels = ['Basics', this.store.isMixed() ? 'Compose and templates' : this.store.isCompose() ? 'Compose file' : 'Pick templates', 'Validate', 'Publish'];
    const now = done.findIndex(d => !d);
    return labels.map((label, i) => ({ label, state: done[i] ? 'done' : i === now ? 'now' : '' }));
  });

  protected readonly validationChip = computed(() => {
    switch (this.store.validation()) {
      case 'running':
        return { tone: 's-work', label: 'Running' };
      case 'done': {
        const problems = this.store.problems();
        const warnings = this.store.warnings();
        if (problems) {
          return { tone: 's-bad', label: `${problems} ${problems === 1 ? 'problem' : 'problems'}` };
        }
        if (warnings) {
          return { tone: 's-warn', label: `${warnings} ${warnings === 1 ? 'warning' : 'warnings'}` };
        }
        return { tone: 's-active', label: 'Passed' };
      }
      default:
        return { tone: 's-off', label: 'Not run' };
    }
  });

  protected readonly unitsLabel = computed(() => {
    if (this.store.isMixed()) {
      const services = this.store.analysis().services.length;
      const vms = this.store.picked().length;
      return `${vms} ${vms === 1 ? 'VM' : 'VMs'}, ${services} ${services === 1 ? 'service' : 'services'}`;
    }
    if (this.store.isCompose()) {
      const count = this.store.analysis().services.length;
      return `${count} ${count === 1 ? 'service' : 'services'}`;
    }
    const count = this.store.picked().length;
    return `${count} ${count === 1 ? 'VM' : 'VMs'}`;
  });

  protected readonly perCopyText = computed(() => {
    const { cpus, memoryGb } = this.store.perCopy();
    if (this.store.hasSpec()) {
      return `${cpus || 'no'} vCPU and ${memoryGb} GB RAM per team copy`;
    }
    if (this.store.isCompose()) {
      const unlimited = this.store.analysis().unlimited.length;
      const declared = `${cpus || 'no'} vCPU and ${memoryGb} GB RAM declared per team copy`;
      return unlimited ? `${declared}, not counting ${unlimited} ${unlimited === 1 ? 'service' : 'services'} without limits` : declared;
    }
    return `${cpus} vCPU and ${memoryGb} GB RAM per team copy`;
  });

  /** What the machines add up to, for the empty spec fields. */
  protected readonly derivedNote = computed(() => {
    const { cpus, memoryGb } = this.store.derived();
    if (!cpus && !memoryGb) return '';
    const unlimited = this.store.isCompose() ? this.store.analysis().unlimited.length : 0;
    return `: ${memoryGb} GB and ${cpus} ${cpus === 1 ? 'core' : 'cores'}${unlimited ? `, plus a default for ${unlimited} ${unlimited === 1 ? 'service' : 'services'} without limits` : ''}`;
  });

  protected readonly specHelp = computed(() => {
    if (this.store.isMixed()) return 'Counts for the VMs on the Proxmox node; the containers count their own limits on the Docker host.';
    if (this.store.isCompose()) return 'Services without their own mem_limit or cpus share what the others leave, so a copy stays within it.';
    return 'Each VM keeps its template\'s own memory and vCPUs; this is what placement counts.';
  });

  protected readonly bridgeNote = computed(() => {
    const networks = this.store.networks().filter(n => n.iface.startsWith('vmbr'));
    return networks.map(n => `${n.iface}${n.cidr ? ' ' + n.cidr : n.address ? ' ' + n.address : ''}`).join(', ');
  });

  constructor() {
    effect(() => {
      const id = this.labId();
      untracked(() => this.store.init(id && id !== 'new' ? id : null));
    });
    effect(() => {
      const name = this.store.name().trim();
      const editing = !!this.store.original();
      if (this.embedded()) return;
      untracked(() => this.crumbs.set([
        { label: 'Build' },
        { label: 'Environments', link: '/build/environments' },
        { label: editing ? name || 'Untitled environment' : 'New environment' },
      ]));
    });
  }

  protected readonly maxMinutes = MAX_LIMIT_MINUTES;
  protected readonly maxSpecMemory = MAX_SPEC_MEMORY_GB;
  protected readonly maxSpecCpu = MAX_SPEC_CPU_CORES;

  /** Empty or 0 derives the figure. */
  protected setSpec(key: keyof CopySpec, event: Event): void {
    const input = event.target as HTMLInputElement;
    const value = specValue(input.value, key === 'memoryGb' ? MAX_SPEC_MEMORY_GB : MAX_SPEC_CPU_CORES);
    input.value = value === null ? '' : String(value);
    this.store.setSpec({ [key]: value });
  }
  protected readonly maxExtensions = MAX_EXTENSIONS;

  /** Empty or 0 turns a limit off. */
  protected setLimit(key: keyof CopyLifetimeLimits, event: Event): void {
    const input = event.target as HTMLInputElement;
    const limit = limitValue(input.value, key === 'maxExtensions' ? MAX_EXTENSIONS : MAX_LIMIT_MINUTES);
    input.value = limit === null ? '' : String(limit);
    this.store.setLifetime({ [key]: limit });
  }

  protected value(event: Event): string {
    return (event.target as HTMLInputElement).value;
  }

  protected gb(bytes: number): number {
    return Math.round((bytes / 1024 ** 3) * 10) / 10;
  }

  protected serverOption(server: Server): string {
    const health = serverHealth(server);
    const kind = serverKindLabel(server);
    return `${server.name} (${health.online ? kind : health.label.toLowerCase()})`;
  }

  protected pickType(type: BuilderType): void {
    this.store.setType(type);
  }

  protected async upload(event: Event): Promise<void> {
    const input = event.target as HTMLInputElement;
    const file = input.files?.[0];
    input.value = '';
    if (!file) {
      return;
    }
    if (file.size > 512 * 1024) {
      this.toast.show('That file is over 512 KB. Compose files are usually a few KB.', 'bad');
      return;
    }
    this.store.setCompose(await file.text());
    this.toast.info(`Loaded ${file.name}. Validate it, then save.`);
  }

  protected async save(): Promise<void> {
    const creating = !this.store.labId();
    try {
      const lab = await this.store.save();
      this.toast.success(creating ? `${lab.name} created` : `${lab.name} saved`);
      if (this.embedded()) {
        this.saved.emit(lab);
      } else if (creating) {
        this.router.navigate(['/build/environments', lab.id], { replaceUrl: true });
      }
    } catch (error) {
      this.toast.error('The lab could not be saved.', error);
    }
  }

  protected async publish(): Promise<void> {
    const creating = !this.store.labId();
    const answer = await firstValueFrom(this.confirm.open({
      title: `Publish ${this.store.name().trim()}?`,
      message: 'Teams see it in the lab catalog and can start their own copy right away.'
        + (this.store.dirty() || creating ? ' Your changes are saved first.' : ''),
      confirmLabel: 'Publish lab',
      tone: 'primary',
      icon: 'layers',
    }));
    if (answer !== 'confirm') {
      return;
    }
    try {
      const lab = await this.store.publish();
      this.toast.success(`${lab.name} is published. Labs that use it can start it now.`);
      if (this.embedded()) {
        this.saved.emit(lab);
      } else if (creating) {
        this.router.navigate(['/build/environments', lab.id], { replaceUrl: true });
      }
    } catch (error) {
      this.toast.error('The lab could not be published.', error);
    }
  }

  protected async unpublish(): Promise<void> {
    const name = this.store.name().trim();
    const answer = await firstValueFrom(this.confirm.open({
      title: `Unpublish ${name}?`,
      message: 'It goes back to a draft: teams no longer see it in the catalog and cannot start it. '
        + 'Teams that stopped their copy keep it in their list until you publish again. '
        + 'While any team has it running or paused it stays published; they need to stop it first.',
      confirmLabel: 'Unpublish',
      tone: 'primary',
      icon: 'layers',
    }));
    if (answer !== 'confirm') {
      return;
    }
    try {
      await this.store.unpublish();
      this.toast.success(`${name} is a draft again`);
    } catch (error) {
      this.toast.error(`${name} could not go back to draft.`, error);
    }
  }

  /** Unsaved edits to this environment. */
  unsaved(): boolean {
    return this.store.dirty();
  }

  canLeave(): boolean | Promise<boolean> {
    if (this.leaving || !this.unsaved()) return true;
    return firstValueFrom(this.confirm.open({
      title: 'Discard your changes?', message: 'Your edits to this environment are not saved and are lost if you leave.',
      confirmLabel: 'Discard changes', cancelLabel: 'Keep editing',
    })).then(answer => answer === 'confirm');
  }

  protected beforeUnload(event: BeforeUnloadEvent): void {
    // Inside the lab editor, that page asks
    if (!this.embedded() && !this.leaving && this.unsaved()) event.preventDefault();
  }

  protected async discard(): Promise<void> {
    if (this.store.dirty()) {
      const answer = await firstValueFrom(this.confirm.open({
        title: 'Discard your changes?',
        message: this.store.labId() ? 'The lab goes back to how it was last saved.' : 'Nothing about this lab has been saved yet.',
        confirmLabel: 'Discard changes',
        cancelLabel: 'Keep editing',
      }));
      if (answer !== 'confirm') {
        return;
      }
    }
    if (this.embedded()) {
      this.cancelled.emit();
      return;
    }
    this.leaving = true;
    this.router.navigate(['/build/environments']);
  }
}
