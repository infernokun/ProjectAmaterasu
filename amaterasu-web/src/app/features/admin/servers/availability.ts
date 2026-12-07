import { StatusTone } from '../../../shared/lab-status';

/** Whether an environment can start on a server (EnvironmentFit on the REST side). */
export type EnvironmentFit = 'READY' | 'MISSING_TEMPLATES' | 'MISSING_IMAGES' | 'NOT_READY' | 'OFFLINE' | 'UNKNOWN' | 'WRONG_TYPE';

export interface FitTemplate {
  vmid: number;
  name: string;
}

/** One environment on one server. */
export interface EnvironmentFitView {
  labId: string;
  labName: string;
  labType: string | null;
  published: boolean;
  fit: EnvironmentFit;
  /** The templates it uses that the node has. */
  templates: FitTemplate[];
  /** Template ids the node does not have. */
  missing: number[];
  note: string | null;
  /** Compose environments: the images it uses that the host has, and those it does not. */
  images?: string[];
  missingImages?: string[];
}

/** One server with every environment's fit on it, from GET /api/remote-server/availability. */
export interface ServerAvailability {
  serverId: string;
  serverName: string;
  serverType: string;
  online: boolean;
  noNewLabs: boolean;
  /** Why the node's templates or the host's images could not be read. */
  problem: string | null;
  environments: EnvironmentFitView[];
}

export interface FitCell {
  tone: StatusTone;
  label: string;
  /** The longer explanation, for a tooltip or a detail line. */
  detail: string;
}

/** How a fit reads in a cell: the label, its colour and why. */
export function fitCell(fit: EnvironmentFitView, server: Pick<ServerAvailability, 'serverName' | 'noNewLabs'>): FitCell {
  const templates = fit.templates.map(t => `${t.name} (${t.vmid})`).join(', ');
  const images = (fit.images ?? []).join(', ');
  const missingImages = fit.missingImages ?? [];
  const compose = fit.labType === 'DOCKER_COMPOSE';
  switch (fit.fit) {
    case 'READY':
      return server.noNewLabs
        ? { tone: 'paused', label: 'No new labs', detail: `Could run here, but new labs are stopped on ${server.serverName}` }
        : { tone: 'active', label: 'Ready', detail: templates || images ? `Has ${templates || images}` : `Can start on ${server.serverName}` };
    case 'MISSING_TEMPLATES':
      return { tone: 'bad', label: `Missing ${fit.missing.join(', ')}`,
        detail: `${server.serverName} has no template ${fit.missing.join(', ')}${templates ? `; it has ${templates}` : ''}` };
    case 'MISSING_IMAGES':
      return { tone: 'bad',
        label: missingImages.length === 1 ? `Missing ${missingImages[0]}` : `Missing ${missingImages.length} images`,
        detail: `${server.serverName} does not have ${missingImages.join(', ')}. Hosts never pull; load ${missingImages.length === 1 ? 'it' : 'them'} on the host${images ? `. It has ${images}` : ''}` };
    case 'NOT_READY':
      return { tone: 'warn', label: 'Not ready', detail: fit.note ?? 'The environment is not ready yet' };
    case 'OFFLINE':
      return { tone: 'off', label: 'Offline', detail: `${server.serverName} is offline, so its ${compose ? 'images' : 'templates'} can't be checked` };
    case 'UNKNOWN':
      return { tone: 'warn', label: "Can't check", detail: fit.note ?? `${server.serverName}'s ${compose ? 'images' : 'templates'} could not be read` };
    default:
      return { tone: 'off', label: '—', detail: fit.note ?? 'Runs on another kind of server' };
  }
}

/** Fits that matter on this server: environments of its kind. */
export function relevant(server: ServerAvailability): EnvironmentFitView[] {
  return server.environments.filter(fit => fit.fit !== 'WRONG_TYPE');
}

/** "Can start 6 of 7 environments", for a server card. */
export function capacityLine(server: ServerAvailability): string {
  const fits = relevant(server);
  if (!fits.length) {
    return 'No environments of this kind yet';
  }
  if (!server.online) {
    return `Offline · ${fits.length} ${fits.length === 1 ? 'environment' : 'environments'} can't be checked`;
  }
  const ready = fits.filter(fit => fit.fit === 'READY').length;
  return `Can start ${ready} of ${fits.length} ${fits.length === 1 ? 'environment' : 'environments'}`;
}

export interface MatrixRow {
  labId: string;
  labName: string;
  published: boolean;
  cells: { serverId: string; fit: EnvironmentFitView; cell: FitCell }[];
}

/** Environments down the side, servers across the top. Rows whose every cell is the wrong kind are left out. */
export function matrix(servers: ServerAvailability[]): MatrixRow[] {
  const rows = new Map<string, MatrixRow>();
  for (const server of servers) {
    for (const fit of server.environments) {
      const row = rows.get(fit.labId) ?? { labId: fit.labId, labName: fit.labName, published: fit.published, cells: [] };
      row.cells.push({ serverId: server.serverId, fit, cell: fitCell(fit, server) });
      rows.set(fit.labId, row);
    }
  }
  return [...rows.values()]
    .filter(row => row.cells.some(c => c.fit.fit !== 'WRONG_TYPE'))
    .sort((a, b) => a.labName.localeCompare(b.labName));
}
