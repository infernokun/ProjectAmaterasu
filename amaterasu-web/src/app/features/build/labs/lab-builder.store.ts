import { computed, inject } from '@angular/core';
import { patchState, signalStore, withComputed, withMethods, withState } from '@ngrx/signals';
import { firstValueFrom } from 'rxjs';
import { LabType } from '../../../enums/lab-type.enum';
import { ServerType } from '../../../enums/server-type.enum';
import { errorMessage } from '../../../core/http-error';
import { RequestState, initialRequestState } from '../../../core/stores/request-status';
import { LabsStore } from '../../../core/stores/labs.store';
import { Server } from '../../admin/servers/servers.service';
import { serverHealth } from '../../admin/servers/server-health';
import { CheckResult, analyzeCompose } from './compose-analysis';
import { Blueprint, BuildOutcome, BuilderBase, CatalogLab, CopyLifetimeLimits, CopySpec, LabBuilderService, LabRequest, Machine, MachineFile,
  MachinePlacement, NO_LIMITS, NO_SPEC, NodeNetwork, VmTemplate } from './lab-builder.service';
import { MAX_FILE_BYTES, MAX_MACHINES, MAX_TOTAL_BYTES, Starter, machinesProblem, newMachine, placement, sameMachines,
  starterMachines } from './machines';

export type BuilderType = LabType.DOCKER_COMPOSE | LabType.VIRTUAL_MACHINE | LabType.MIXED;
/** Where a Docker environment's compose file comes from: pasted, or written from base machines. */
export type DockerSource = 'compose' | 'machines';
type Load = 'idle' | 'loading' | 'loaded' | 'error';

export const STARTER_COMPOSE = `services:
  web:
    image: nginx:1.27-alpine
    mem_limit: 256m
`;

interface BuilderState extends RequestState {
  labId: string | null;
  original: CatalogLab | null;
  type: BuilderType;
  name: string;
  version: string;
  capacity: number;
  description: string;
  lifetime: CopyLifetimeLimits;
  /** The Security Onion dataset; empty for none. */
  dataset: string;
  /** Players may open VM consoles on a shared copy. */
  sharedConsoles: boolean;
  /** What one copy needs; null figures are derived. */
  spec: CopySpec;
  servers: Server[];
  serverId: string | null;
  compose: string;
  /** The file as last loaded or saved, to tell whether it changed. */
  savedCompose: string | null;
  composeLoad: Load;
  composeError: string;
  templates: VmTemplate[];
  templatesLoad: Load;
  templatesError: string;
  networks: NodeNetwork[];
  picked: number[];
  source: DockerSource;
  bases: BuilderBase[];
  basesLoad: Load;
  basesError: string;
  machines: Machine[];
  /** The machines as last loaded or saved, to tell whether they changed. */
  savedMachines: Machine[] | null;
  machineFiles: MachineFile[];
  blueprint: Blueprint | null;
  uploading: number;
  building: boolean;
  buildOutcome: BuildOutcome | null;
  validation: 'idle' | 'running' | 'done';
  results: CheckResult[];
  saving: boolean;
  dirty: boolean;
  savedAt: number | null;
}

const initial: BuilderState = {
  labId: null, original: null, type: LabType.DOCKER_COMPOSE, name: '', version: '1.0.0', capacity: 10, description: '', lifetime: NO_LIMITS, dataset: '', sharedConsoles: false, spec: NO_SPEC,
  servers: [], serverId: null, compose: STARTER_COMPOSE, savedCompose: null, composeLoad: 'idle', composeError: '',
  templates: [], templatesLoad: 'idle', templatesError: '', networks: [], picked: [], validation: 'idle', results: [],
  source: 'compose', bases: [], basesLoad: 'idle', basesError: '', machines: [], savedMachines: null, machineFiles: [], blueprint: null,
  uploading: 0, building: false, buildOutcome: null,
  saving: false, dirty: false, savedAt: null, ...initialRequestState,
};

const GB = 1024 ** 3;
export const MAX_LIMIT_MINUTES = 7 * 24 * 60;
export const MAX_EXTENSIONS = 100;

const DATASET = /^[a-z0-9][a-z0-9-]{1,62}$/;

/** Why a Security Onion dataset name would be refused; null when it is fine or empty. */
export function datasetProblem(name: string): string | null {
  const trimmed = name.trim();
  return !trimmed || DATASET.test(trimmed) ? null
    : 'Use 2 to 63 lowercase letters, digits and dashes, starting with a letter or digit';
}

export const MAX_SPEC_MEMORY_GB = 1024;
export const MAX_SPEC_CPU_CORES = 256;

/** A per-copy figure typed into the builder: empty or 0 is derived, else at least 0.1, two decimals at most. */
export function specValue(text: string, max: number): number | null {
  const value = Number(text);
  if (text.trim() === '' || !Number.isFinite(value) || value <= 0) return null;
  return Math.min(max, Math.max(0.1, Math.round(value * 100) / 100));
}

/** A limit typed into the builder: empty or below 1 is off, anything else a whole number up to `max`. */
export function limitValue(text: string, max: number): number | null {
  const value = Math.round(Number(text));
  return text.trim() === '' || !Number.isFinite(value) || value < 1 ? null : Math.min(value, max);
}

/**
 * One builder for Docker Compose, Proxmox VM and mixed labs: details, source, validation and capacity. A mixed lab
 * has templates on a Proxmox node and a compose file; a compose network named after a template's bridge is shared.
 */
export const LabBuilderStore = signalStore(
  withState<BuilderState>(initial),
  withComputed(store => {
    const compose = computed(() => store.type() === LabType.DOCKER_COMPOSE);
    const mixed = computed(() => store.type() === LabType.MIXED);
    const isMachines = computed(() => compose() && store.source() === 'machines');
    /** A pasted compose file is edited here. */
    const hasCompose = computed(() => (compose() && !isMachines()) || mixed());
    const hasVms = computed(() => !compose());
    const wantedServerType = computed(() => (compose() ? ServerType.DOCKER_HOST : ServerType.PROXMOX));
    const serversForType = computed(() => store.servers().filter(server => server.serverType === wantedServerType()));
    const server = computed(() => serversForType().find(s => s.id === store.serverId()) ?? null);
    const analysis = computed(() => analyzeCompose(store.compose()));
    const selectedTemplates = computed(() => store.templates().filter(t => store.picked().includes(t.vmid)));
    /** What the machines are configured for: the templates, and the services' declared limits. */
    const derived = computed(() => {
      const containers = hasCompose() ? analysis().perCopy : { cpus: 0, memoryGb: 0 };
      const vms = hasVms() ? selectedTemplates() : [];
      return {
        cpus: Math.round((containers.cpus + vms.reduce((sum, t) => sum + t.cpus, 0)) * 10) / 10,
        memoryGb: Math.round((containers.memoryGb + vms.reduce((sum, t) => sum + t.maxmem, 0) / GB) * 10) / 10,
      };
    });
    /** What one copy reserves: the author's figures where set. */
    const perCopy = computed(() => ({
      cpus: store.spec().cpuCores ?? derived().cpus,
      memoryGb: store.spec().memoryGb ?? derived().memoryGb,
    }));
    const problems = computed(() => store.results().filter(r => r.tone === 'bad').length);
    const warnings = computed(() => store.results().filter(r => r.tone === 'warn').length);
    const machinesProblemText = computed(() => machinesProblem(store.machines()));
    const machinesChanged = computed(() => !sameMachines(store.machines(), store.savedMachines()));
    /** The hosts have images of the machines as they are here. */
    const built = computed(() => !!store.blueprint() && !store.blueprint()!.changedSinceBuild && !machinesChanged());
    const sourceReady = computed(() => (isMachines() ? !machinesProblemText()
      : (!hasCompose() || analysis().ok) && (!hasVms() || store.picked().length > 0)));
    const sourceName = computed(() => (isMachines() ? 'machines' : mixed() ? 'compose file and templates' : compose() ? 'compose file' : 'templates'));
    return {
      isCompose: compose,
      isMixed: mixed,
      isMachines,
      machinesProblem: machinesProblemText,
      machinesChanged,
      built,
      canAddMachine: computed(() => store.machines().length < MAX_MACHINES && store.bases().length > 0),
      hasCompose,
      hasVms,
      sourceName,
      serversForType,
      server,
      analysis,
      selectedTemplates,
      derived,
      perCopy,
      hasSpec: computed(() => store.spec().memoryGb !== null || store.spec().cpuCores !== null),
      problems,
      warnings,
      sourceReady,
      composeChanged: computed(() => store.savedCompose() === null || store.savedCompose() !== store.compose()),
      validated: computed(() => store.validation() === 'done' && problems() === 0),
      published: computed(() => !!store.original()?.published),
      /** Why Publish lab is not available yet, or null when it is. */
      publishBlocker: computed<string | null>(() => {
        if (!store.name().trim() || store.capacity() < 1 || !sourceReady()) {
          return `Fill in the basics and the ${sourceName()} first`;
        }
        if (datasetProblem(store.dataset())) {
          return 'Fix the Security Onion dataset name first';
        }
        if (isMachines()) {
          if (!store.labId() || store.dirty()) return 'Save the draft, then build the machines';
          return built() && store.original()?.ready ? null : 'Build the machines first';
        }
        if (store.validation() === 'done' && problems() > 0) {
          return 'Fix the problems Validation found first';
        }
        if (hasCompose() && (!store.labId() || store.dirty() || !store.original()?.ready)) {
          return store.labId() && !store.dirty()
            ? 'Validate first. A Docker host has to accept the saved file; a check also runs every minute.'
            : 'Save the draft, then validate it on a Docker host';
        }
        return null;
      }),
      datasetProblem: computed(() => datasetProblem(store.dataset())),
      canSave: computed(() => !!store.name().trim() && store.capacity() >= 1 && !!server() && sourceReady() && !store.saving()
        && !datasetProblem(store.dataset())),
      capacityCheck: computed(() => {
        const stats = server()?.stats;
        const copies = Math.max(1, store.capacity());
        const needCpu = Math.round(perCopy().cpus * copies * 10) / 10;
        const needMem = Math.round(perCopy().memoryGb * copies * 10) / 10;
        const health = server() ? serverHealth(server()!) : null;
        const measured = !!stats && health?.online && stats.totalRam > 0;
        const meter = (need: number, have: number) => {
          const pct = have > 0 ? Math.min(100, Math.round((need / have) * 100)) : 0;
          return { pct, level: pct >= 100 ? 'bad' : pct >= 75 ? 'warn' : 'ok' };
        };
        return {
          measured: !!measured,
          cpu: { ...meter(needCpu, stats?.cpu ?? 0), text: `${needCpu} of ${stats?.cpu ?? 0} vCPU` },
          memory: { ...meter(needMem, stats?.availableRam ?? 0), text: `${needMem} of ${Math.round(stats?.availableRam ?? 0)} GB` },
          overMemory: !!measured && needMem > (stats?.availableRam ?? 0),
        };
      }),
    };
  }),
  withMethods((store, api = inject(LabBuilderService), labs = inject(LabsStore)) => {
    const resetValidation = () => patchState(store, { validation: 'idle', results: [] });

    const loadTemplates = async (serverId: string) => {
      patchState(store, { templatesLoad: 'loading', templatesError: '', templates: [], networks: [] });
      try {
        const [templates, networks] = await Promise.all([
          firstValueFrom(api.templates(serverId)),
          firstValueFrom(api.networks(serverId)).catch(() => [] as NodeNetwork[]),
        ]);
        patchState(store, { templates: [...templates].sort((a, b) => a.vmid - b.vmid), networks, templatesLoad: 'loaded' });
      } catch (error) {
        patchState(store, { templatesLoad: 'error', templatesError: errorMessage(error) ?? 'The node did not answer.' });
      }
    };

    const loadCompose = async (labId: string, serverId: string) => {
      patchState(store, { composeLoad: 'loading', composeError: '' });
      try {
        const yml = await firstValueFrom(api.composeFile(labId, serverId));
        patchState(store, { compose: yml, savedCompose: yml, composeLoad: 'loaded' });
      } catch (error) {
        patchState(store, {
          compose: '', savedCompose: null, composeLoad: 'error',
          composeError: errorMessage(error) ?? 'The file could not be read from the server.',
        });
      }
    };

    const loadBases = async (serverId: string) => {
      const server = store.servers().find(s => s.id === serverId);
      if (server?.dockerConnection !== 'AGENT') {
        patchState(store, { bases: [], basesLoad: 'error',
          basesError: `${server?.name ?? 'This server'} does not run the Amaterasu agent. Base machines need a Docker host with the agent.` });
        return;
      }
      patchState(store, { basesLoad: 'loading', basesError: '' });
      try {
        patchState(store, { bases: await firstValueFrom(api.bases(serverId)), basesLoad: 'loaded' });
      } catch (error) {
        patchState(store, { bases: [], basesLoad: 'error', basesError: errorMessage(error) ?? 'The host did not answer.' });
      }
    };

    const showBlueprint = (blueprint: Blueprint) => patchState(store, {
      blueprint, machines: blueprint.machines, savedMachines: blueprint.machines, machineFiles: blueprint.files,
    });

    const loadSource = (serverId: string | null) => {
      if (!serverId) {
        return;
      }
      if (store.isMachines()) {
        loadBases(serverId);
      }
      if (store.hasVms()) {
        loadTemplates(serverId);
      }
      if (store.hasCompose() && store.labId()) {
        loadCompose(store.labId()!, serverId);
      }
    };

    /** A server for the lab's type: online ones first, and for base machines a host with the agent. */
    const pickServer = (): string | null => {
      const candidates = store.isMachines()
        ? [...store.serversForType()].sort((a, b) => Number(b.dockerConnection === 'AGENT') - Number(a.dockerConnection === 'AGENT'))
        : store.serversForType();
      const online = candidates.find(server => serverHealth(server).online && (!store.isMachines() || server.dockerConnection === 'AGENT'));
      return (online ?? candidates[0])?.id ?? null;
    };

    const machineChanged = (machines: Machine[]) => patchState(store, { machines, dirty: true, buildOutcome: null });

    const validateCompose = async (): Promise<CheckResult[]> => {
      const results = [...store.analysis().results];
      if (!store.analysis().ok) {
        return results;
      }
      const server = store.server();
      try {
        const parsed = await firstValueFrom(api.validateYaml(store.compose()));
        results.push(parsed
          ? { tone: 'active', title: 'The API accepts the file', body: 'It parses on the server as well.' }
          : { tone: 'bad', title: 'The API could not parse the file', body: 'Check indentation and quoting.' });
      } catch (error) {
        results.push({ tone: 'bad', title: 'The file could not be checked', body: errorMessage(error) ?? 'The API did not answer.' });
      }
      if (!server) {
        return results;
      }
      if (store.isMixed()) {
        results.push({
          tone: 'work', title: 'A Docker host checks the saved file within a minute',
          body: 'The containers run on a Docker host with the agent, picked when a copy starts. Load the images on every such host.',
        });
        return results;
      }
      if (!store.labId() || store.composeChanged()) {
        results.push({
          tone: 'work', title: `Save to check it on ${server.name}`,
          body: 'The saved file is what Amaterasu sends to a host when a copy starts.',
        });
        return results;
      }
      try {
        const check = await firstValueFrom(api.checkOnServer(store.labId()!, server.id));
        const agent = server.dockerConnection === 'AGENT';
        if (check.valid) {
          results.push({ tone: 'active', title: `${server.name} accepts the file`,
            body: agent ? 'docker compose config and the agent\'s policy pass on the saved file.' : 'docker compose config passes on the saved file.' });
        } else {
          results.push({ tone: 'bad', title: `${server.name} does not accept the file`,
            body: check.errors.length ? check.errors.join('; ') : 'Run docker compose config on the host to see the error, then fix the file.' });
        }
        if (check.missingImages.length) {
          results.push({ tone: 'warn', title: `${server.name} does not have ${check.missingImages.join(', ')}`,
            body: 'Hosts never pull images. Load them on every host that should run this lab; copies only start where every image is.' });
        } else if (check.valid && check.images.length) {
          results.push({ tone: 'active', title: `Every image is on ${server.name}`, body: check.images.join(', ') });
        }
        const original = store.original();
        if (original && original.ready !== check.valid) {
          patchState(store, { original: { ...original, ready: check.valid } });
        }
      } catch (error) {
        results.push({ tone: 'bad', title: `Could not reach ${server.name}`, body: errorMessage(error) ?? 'The host did not answer.' });
      }
      return results;
    };

    const validateVms = async (): Promise<CheckResult[]> => {
      const server = store.server();
      if (!server) {
        return [{ tone: 'bad', title: 'Choose a Proxmox node', body: 'Templates are cloned from the node you pick.' }];
      }
      const selected = store.selectedTemplates();
      const missing = store.picked().filter(vmid => !store.templates().some(t => t.vmid === vmid));
      const results: CheckResult[] = [];
      if (selected.length) {
        results.push({
          tone: 'active', title: `${selected.length} ${selected.length === 1 ? 'template' : 'templates'} found on ${server.name}`,
          body: selected.map(t => t.name).join(', '),
        });
      }
      for (const vmid of missing) {
        results.push({ tone: 'bad', title: `VMID ${vmid} is no longer a template on ${server.name}`, body: 'Pick it again or remove it from the lab.' });
      }
      const bridges = new Set<string>();
      const noCard: string[] = [];
      for (const template of selected) {
        try {
          const cards = await firstValueFrom(api.networkCards(server.id, template.vmid));
          const values = Object.values(cards);
          if (!values.length) {
            noCard.push(template.name);
          }
          values.forEach(card => {
            const bridge = /bridge=([^,]+)/.exec(card)?.[1];
            if (bridge) {
              bridges.add(bridge);
            }
          });
        } catch (error) {
          results.push({ tone: 'bad', title: `Could not read ${template.name}`, body: errorMessage(error) ?? 'The node did not answer.' });
        }
      }
      if (noCard.length) {
        results.push({ tone: 'warn', title: `${noCard.join(', ')} ${noCard.length === 1 ? 'has' : 'have'} no network card`, body: 'Teams can only reach it through the Proxmox console.' });
      } else if (selected.length) {
        results.push({ tone: 'active', title: 'Every template has a network card', body: "Each card moves to the team copy's private bridge at start." });
      }
      const known = new Set(store.networks().map(n => n.iface));
      const shared = store.isMixed() ? new Set(store.analysis().networks.filter(n => bridges.has(n))) : new Set<string>();
      for (const bridge of bridges) {
        results.push(shared.has(bridge)
          ? { tone: 'active', title: `${bridge} is shared with the containers`, body: `Each team copy gets a VXLAN network joining these VMs and the compose network ${bridge}.` }
          : known.size && !known.has(bridge)
          ? { tone: 'bad', title: `${bridge} does not exist on ${server.name}`, body: 'The templates point at a bridge the node does not have.' }
          : { tone: 'active', title: `Each team copy gets a private copy of ${bridge}`, body: 'Created at start as abrN, with no host address.' });
      }
      if (store.isMixed() && selected.length && !shared.size) {
        results.push({ tone: 'bad', title: 'No network is shared between the VMs and the containers',
          body: `Name a compose network after the bridge of the template NICs it should join${bridges.size ? ` (${[...bridges].join(', ')})` : ''}, and give it the same fixed subnet.` });
      }
      const totalMem = store.perCopy().memoryGb * Math.max(1, store.capacity());
      if (selected.length && totalMem > 0) {
        results.push({ tone: 'work', title: `${store.capacity()} copies use ${Math.round(totalMem)} GB of memory`, body: 'Check that the node has room before an event.' });
      }
      return results;
    };

    /** Creates or updates the lab, uploading the compose file when it changed. */
    const save = async (): Promise<CatalogLab> => {
      const server = store.server();
      if (!server) {
        throw new Error('Choose a server first');
      }
      patchState(store, { saving: true });
      try {
        const request: LabRequest = {
          name: store.name().trim(),
          description: store.description().trim(),
          version: store.version().trim(),
          labType: store.type(),
          capacity: store.capacity(),
          copyLifetime: store.lifetime(),
          copySpec: store.spec(),
          ...(store.hasCompose() ? { dockerFile: store.compose() } : {}),
          ...(store.isMachines() && !store.labId() ? { machines: true } : {}),
          ...(store.hasVms() ? { vms: store.picked(), sharedConsolesForPlayers: store.sharedConsoles() } : {}),
        };
        const dataset = store.dataset().trim();
        let lab: CatalogLab;
        if (store.labId()) {
          if (dataset !== (store.original()?.securityOnionDataset ?? '')) {
            request.securityOnionDataset = dataset;
          }
          lab = await firstValueFrom(api.update(store.labId()!, request));
          if (store.hasCompose() && store.composeChanged()) {
            await firstValueFrom(api.uploadCompose(lab.id, server.id, store.compose()));
          }
        } else {
          if (dataset) {
            request.securityOnionDataset = dataset;
          }
          lab = await firstValueFrom(api.create(request, server.id));
        }
        if (store.isMachines() && (!store.labId() || store.machinesChanged())) {
          showBlueprint(await firstValueFrom(api.saveBlueprint(lab.id, store.machines())));
        }
        patchState(store, {
          labId: lab.id, original: lab, dirty: false, savedAt: Date.now(),
          savedCompose: store.hasCompose() ? store.compose() : store.savedCompose(),
        });
        labs.load(true);
        return lab;
      } finally {
        patchState(store, { saving: false });
      }
    };

    return {
      save,
      async init(labId: string | null): Promise<void> {
        patchState(store, { ...initial, labId, status: 'loading' });
        try {
          const [servers, lab] = await Promise.all([
            firstValueFrom(api.servers()),
            labId ? firstValueFrom(api.lab(labId)) : Promise.resolve(null),
          ]);
          patchState(store, { servers });
          if (lab) {
            patchState(store, {
              original: lab,
              source: lab.machineBuilder ? 'machines' : 'compose',
              type: lab.labType === LabType.VIRTUAL_MACHINE || lab.labType === LabType.MIXED ? lab.labType : LabType.DOCKER_COMPOSE,
              name: lab.name, version: lab.version, capacity: lab.capacity, description: lab.description,
              picked: [...lab.vmIds], compose: '', lifetime: { ...NO_LIMITS, ...lab.copyLifetime },
              dataset: lab.securityOnionDataset ?? '', sharedConsoles: !!lab.sharedConsolesForPlayers,
              spec: { ...NO_SPEC, ...lab.copySpec },
            });
          }
          if (lab?.machineBuilder) {
            showBlueprint(await firstValueFrom(api.blueprint(lab.id)));
          }
          const serverId = pickServer();
          patchState(store, { serverId, status: 'loaded' });
          loadSource(serverId);
        } catch (error) {
          patchState(store, { status: 'error', error: errorMessage(error) ?? 'The lab could not be loaded.' });
        }
      },
      setType(type: BuilderType): void {
        if (store.labId() || store.type() === type) {
          return;
        }
        patchState(store, { type, picked: [], templates: [], templatesLoad: 'idle', dirty: true });
        resetValidation();
        const serverId = pickServer();
        patchState(store, { serverId });
        loadSource(serverId);
      },
      /** Paste a compose file, or build from base machines; fixed once the environment exists. */
      setSource(source: DockerSource): void {
        if (store.labId() || store.source() === source || !store.isCompose()) {
          return;
        }
        patchState(store, { source, dirty: true });
        resetValidation();
        const serverId = pickServer();
        patchState(store, { serverId });
        loadSource(serverId);
      },
      /** The machines of an empty environment, from a starter; false when the host lacks a base it needs. */
      addStarter(starter: Starter): boolean {
        const machines = starterMachines(starter, store.bases());
        if (!machines) return false;
        machineChanged(machines);
        return true;
      },
      addMachine(image: string): void {
        const base = store.bases().find(b => b.image === image);
        if (!base || store.machines().length >= MAX_MACHINES) return;
        machineChanged([...store.machines(), newMachine(base, store.machines().map(m => m.name))]);
      },
      removeMachine(index: number): void {
        machineChanged(store.machines().filter((_, i) => i !== index));
      },
      updateMachine(index: number, patch: Partial<Pick<Machine, 'name' | 'setup'>>): void {
        machineChanged(store.machines().map((machine, i) => (i === index ? { ...machine, ...patch } : machine)));
      },
      /** Uploads files and places each in the machine's file folder. The environment must be saved first. */
      async addFiles(index: number, files: File[]): Promise<MachineFile[]> {
        const labId = store.labId();
        if (!labId) throw new Error('Save the draft first, then add files');
        const tooBig = files.find(file => file.size > MAX_FILE_BYTES);
        if (tooBig) throw new Error(`${tooBig.name} is over 50 MB`);
        const total = store.machineFiles().reduce((sum, file) => sum + file.size, 0) + files.reduce((sum, file) => sum + file.size, 0);
        if (total > MAX_TOTAL_BYTES) throw new Error('An environment\'s files can be up to 200 MB in all');
        patchState(store, { uploading: store.uploading() + files.length });
        const added: MachineFile[] = [];
        try {
          for (const file of files) {
            const saved = await firstValueFrom(api.uploadMachineFile(labId, file));
            added.push(saved);
            const machine = store.machines()[index];
            const base = store.bases().find(b => b.image === machine?.base);
            patchState(store, { machineFiles: [...store.machineFiles(), saved] });
            if (machine) {
              machineChanged(store.machines().map((m, i) => (i === index ? { ...m, files: [...m.files, placement(saved.id, saved.name, base)] } : m)));
            }
          }
        } finally {
          patchState(store, { uploading: Math.max(0, store.uploading() - files.length) });
        }
        return added;
      },
      updateFile(index: number, fileIndex: number, patch: Partial<MachinePlacement>): void {
        machineChanged(store.machines().map((machine, i) => (i !== index ? machine
          : { ...machine, files: machine.files.map((file, f) => (f === fileIndex ? { ...file, ...patch } : file)) })));
      },
      removeFile(index: number, fileIndex: number): void {
        machineChanged(store.machines().map((machine, i) => (i !== index ? machine
          : { ...machine, files: machine.files.filter((_, f) => f !== fileIndex) })));
      },
      /** Saves if needed, then builds every machine on the Docker hosts. */
      async build(): Promise<BuildOutcome> {
        if (store.dirty() || !store.labId() || store.machinesChanged()) {
          await save();
        }
        patchState(store, { building: true, buildOutcome: null });
        try {
          const outcome = await firstValueFrom(api.build(store.labId()!));
          showBlueprint(outcome.blueprint);
          const original = store.original();
          patchState(store, { buildOutcome: outcome, ...(original ? { original: { ...original, ready: outcome.blueprint.ready } } : {}) });
          labs.load(true);
          return outcome;
        } finally {
          patchState(store, { building: false });
        }
      },
      update(patch: Partial<Pick<BuilderState, 'name' | 'version' | 'capacity' | 'description'>>): void {
        patchState(store, { ...patch, dirty: true });
      },
      setLifetime(patch: Partial<CopyLifetimeLimits>): void {
        patchState(store, { lifetime: { ...store.lifetime(), ...patch }, dirty: true });
      },
      setDataset(dataset: string): void {
        patchState(store, { dataset, dirty: true });
      },
      setSpec(patch: Partial<CopySpec>): void {
        patchState(store, { spec: { ...store.spec(), ...patch }, dirty: true });
      },
      setSharedConsoles(sharedConsoles: boolean): void {
        patchState(store, { sharedConsoles, dirty: true });
      },
      setServer(serverId: string): void {
        patchState(store, { serverId });
        resetValidation();
        loadSource(serverId);
      },
      reloadTemplates(): void {
        if (store.serverId()) {
          loadTemplates(store.serverId()!);
        }
      },
      setCompose(compose: string): void {
        if (compose !== store.compose()) {
          patchState(store, { compose, dirty: true });
          resetValidation();
        }
      },
      toggleTemplate(vmid: number): void {
        const picked = store.picked();
        patchState(store, { picked: picked.includes(vmid) ? picked.filter(id => id !== vmid) : [...picked, vmid], dirty: true });
        resetValidation();
      },
      async validate(): Promise<void> {
        patchState(store, { validation: 'running', results: [] });
        const results = store.isMixed() ? [...await validateVms(), ...await validateCompose()]
          : store.isCompose() ? await validateCompose() : await validateVms();
        patchState(store, { validation: 'done', results });
      },
      /** Saves if needed, then makes the lab visible to teams. */
      async publish(): Promise<CatalogLab> {
        if (store.dirty() || !store.labId()) {
          await save();
        }
        patchState(store, { saving: true });
        try {
          const lab = await firstValueFrom(api.publish(store.labId()!));
          patchState(store, { original: lab, savedAt: Date.now() });
          labs.load(true);
          return lab;
        } finally {
          patchState(store, { saving: false });
        }
      },
      /** Back to a draft; the API refuses while a team has it deployed. */
      async unpublish(): Promise<CatalogLab> {
        patchState(store, { saving: true });
        try {
          const lab = await firstValueFrom(api.unpublish(store.labId()!));
          patchState(store, { original: lab, savedAt: Date.now() });
          labs.load(true);
          return lab;
        } finally {
          patchState(store, { saving: false });
        }
      },
    };
  }),
);
