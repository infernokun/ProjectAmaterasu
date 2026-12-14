import { Blueprint, BuilderBase, Machine, MachinePlacement } from './lab-builder.service';

/** Mirrors MachineBlueprints in the API. */
export const MAX_MACHINES = 6;
export const MAX_SETUP_BYTES = 64 * 1024;
export const MAX_FILE_BYTES = 50 * 1024 * 1024;
export const MAX_TOTAL_BYTES = 200 * 1024 * 1024;
const NAME = /^[a-z][a-z0-9-]{0,30}$/;
export const OWNER = /^[a-z_][a-z0-9_-]{0,31}$/;
export const MODE = /^[0-7]{3,4}$/;

export type Starter = 'linux' | 'web' | 'database';

export const OWNERS = ['root', 'player', 'www-data', 'postgres'];
export const MODES: { value: string; label: string }[] = [
  { value: '0644', label: '0644' },
  { value: '0600', label: '0600' },
  { value: '0640', label: '0640' },
  { value: '0755', label: '0755' },
  { value: '4755', label: '4755 setuid' },
];

/** The base for a starter or a well-known kind: by its id, else by what it is. */
export function findBase(bases: BuilderBase[], kind: 'linux' | 'web' | 'postgres'): BuilderBase | undefined {
  return bases.find(base => base.id === kind) ?? (kind === 'linux' ? bases.find(base => base.role === 'bastion') : undefined);
}

/** A machine's default hostname from its base: box, web, db, else the base's id. */
export function defaultName(base: BuilderBase, taken: string[]): string {
  const wanted = base.id === 'linux' || base.role === 'bastion' ? 'box' : base.id === 'postgres' ? 'db'
    : base.id.toLowerCase().replace(/[^a-z0-9-]/g, '').replace(/^[^a-z]+/, '').slice(0, 28) || 'machine';
  if (!taken.includes(wanted)) return wanted;
  for (let n = 2; ; n++) {
    if (!taken.includes(`${wanted}${n}`)) return `${wanted}${n}`;
  }
}

export function newMachine(base: BuilderBase, taken: string[]): Machine {
  return { name: defaultName(base, taken), base: base.image, role: base.role, accounts: base.accounts, setup: null, files: [] };
}

/** The machines a starter adds: a Linux box, plus a web server or a database. */
export function starterMachines(starter: Starter, bases: BuilderBase[]): Machine[] | null {
  const linux = findBase(bases, 'linux');
  const extra = starter === 'web' ? findBase(bases, 'web') : starter === 'database' ? findBase(bases, 'postgres') : undefined;
  if (!linux || (starter !== 'linux' && !extra)) return null;
  const machines = [newMachine(linux, [])];
  if (extra) machines.push(newMachine(extra, machines.map(m => m.name)));
  return machines;
}

/** Who owns an uploaded file by default: the player on a Linux box, the web server on a web server, else root. */
export function defaultOwner(base: BuilderBase | undefined): string {
  if (!base) return 'root';
  if (base.id === 'linux' || base.role === 'bastion') return 'player';
  return base.id === 'web' ? 'www-data' : 'root';
}

export function defaultPath(base: BuilderBase | undefined, fileName: string): string {
  const folder = (base?.files || '/root').replace(/\/+$/, '');
  return `${folder}/${fileName}`;
}

export function placement(id: string, fileName: string, base: BuilderBase | undefined): MachinePlacement {
  return { id, path: defaultPath(base, fileName), owner: defaultOwner(base), mode: '0644' };
}

/** Why a path would be refused; null when it is fine. */
export function pathProblem(path: string): string | null {
  const trimmed = path.trim();
  if (!trimmed.startsWith('/')) return 'Start the path with /';
  if (trimmed.endsWith('/')) return 'End the path with the file name';
  // eslint-disable-next-line no-control-regex
  if (/[\u0000-\u001f\u007f]/.test(trimmed)) return 'Remove the control characters';
  if (trimmed.split('/').some(part => part === '.' || part === '..')) return 'Paths cannot contain . or .. folders';
  return null;
}

/** The first thing that keeps these machines from being saved and built; null when there is none. */
export function machinesProblem(machines: Machine[]): string | null {
  if (!machines.length) return 'Add a machine';
  if (machines.length > MAX_MACHINES) return `An environment can have up to ${MAX_MACHINES} machines`;
  const names = new Set<string>();
  for (const machine of machines) {
    if (!NAME.test(machine.name)) return `Name "${machine.name}": use lowercase letters, digits and dashes, starting with a letter`;
    if (names.has(machine.name)) return `Two machines are named ${machine.name}`;
    names.add(machine.name);
    if (new TextEncoder().encode(machine.setup ?? '').length > MAX_SETUP_BYTES) return `The setup script of ${machine.name} is over 64 KB`;
    const paths = new Set<string>();
    for (const file of machine.files) {
      const problem = pathProblem(file.path);
      if (problem) return `${machine.name}: ${problem} (${file.path || 'empty path'})`;
      const normal = file.path.trim().replace(/\/+/g, '/');
      if (paths.has(normal)) return `${machine.name} has two files at ${normal}`;
      paths.add(normal);
      if (file.owner && !OWNER.test(file.owner)) return `${machine.name}: owner "${file.owner}" is not a valid user name`;
      if (file.mode && !MODE.test(file.mode)) return `${machine.name}: mode "${file.mode}" is not an octal mode such as 0644`;
    }
  }
  const bastions = machines.filter(machine => machine.role === 'bastion').length;
  if (bastions === 0) return 'Add a Linux box: players need one machine to SSH into';
  if (bastions > 1) return 'Only one machine can be the one players SSH into';
  return null;
}

/** The status line under Build. */
export function buildState(blueprint: Blueprint | null, unsaved: boolean, when: (iso: string) => string): string {
  if (!blueprint || (blueprint.builtVersion === null && !unsaved && !blueprint.machines.length)) return '';
  if (unsaved || blueprint.changedSinceBuild) {
    return blueprint.builtVersion === null ? 'Not built yet: build it before players can start it'
      : 'Changed since the last build: build again before players can start it';
  }
  return `Built version ${blueprint.builtVersion}${blueprint.builtAt ? ` · ${when(blueprint.builtAt)}` : ''}`;
}

export function sameMachines(a: Machine[], b: Machine[] | null): boolean {
  return !!b && JSON.stringify(a.map(normal)) === JSON.stringify(b.map(normal));
}

/** As the API stores it, for comparing: blank setup, owner and mode are none. */
function normal(machine: Machine): Machine {
  return {
    name: machine.name, base: machine.base, role: machine.role, accounts: !!machine.accounts, setup: machine.setup?.trim() ? machine.setup : null,
    files: machine.files.map(f => ({ id: f.id, path: f.path, owner: f.owner?.trim() || null, mode: f.mode?.trim() || null })),
  };
}
