import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { environmentStatus } from './environment-status';

const MINUTE = 60_000;
/** A toast this long before an automatic pause. */
export const WARN_BEFORE_MS = 5 * MINUTE;
/** Extend shows up this close to the deadline. */
export const EXTEND_WITHIN_MS = 15 * MINUTE;

/** When a running copy pauses on its own, from its environment's limits. */
export interface CopyLifetime {
  /** Epoch ms of the lifetime pause; null without a lifetime. */
  expiresAt: number | null;
  /** Epoch ms of the idle pause if nobody works in it; null without an idle limit. */
  idleAt: number | null;
  idleMinutes: number | null;
  extendMinutes: number | null;
  extensionsLeft: number;
}

/** The next automatic pause and why. */
export interface NextPause {
  at: number;
  kind: 'lifetime' | 'idle';
}

const positive = (value: number | null | undefined) => (value && value > 0 ? value : null);
const time = (iso: string | null | undefined) => {
  const at = iso ? Date.parse(iso) : NaN;
  return Number.isNaN(at) ? null : at;
};

/** Null when the copy is not running or its environment has no limits. */
export function copyLifetime(tracker: LabTracker | null | undefined): CopyLifetime | null {
  if (!tracker || environmentStatus(tracker) !== 'RUNNING') return null;
  const lab = tracker.labStarted;
  const lifetime = positive(lab?.copyLifetimeMinutes);
  // The API's figure also covers the default for a player's own copy
  const idleMinutes = positive(tracker.idlePauseMinutes ?? lab?.idlePauseMinutes);
  const expiresAt = lifetime ? time(tracker.expiresAt) : null;
  const lastActivity = time(tracker.lastActivityAt);
  const idleAt = idleMinutes && lastActivity !== null ? lastActivity + idleMinutes * MINUTE : null;
  if (expiresAt === null && !idleMinutes) return null;
  const max = positive(lab?.maxExtensions) ?? 0;
  return {
    expiresAt, idleAt, idleMinutes,
    extendMinutes: positive(lab?.extendMinutes),
    extensionsLeft: Math.max(0, max - (tracker.extensionsUsed ?? 0)),
  };
}

export function nextPause(life: CopyLifetime): NextPause | null {
  const lifetime = life.expiresAt !== null ? { at: life.expiresAt, kind: 'lifetime' as const } : null;
  const idle = life.idleAt !== null ? { at: life.idleAt, kind: 'idle' as const } : null;
  if (lifetime && idle) return idle.at < lifetime.at ? idle : lifetime;
  return lifetime ?? idle;
}

export function canExtend(life: CopyLifetime): boolean {
  return life.expiresAt !== null && !!life.extendMinutes && life.extensionsLeft > 0;
}

/** "42 m", "1 h", "1 h 5 m"; under a minute rounds up to "1 m". */
export function minutes(total: number): string {
  const m = Math.max(1, Math.round(total));
  const h = Math.floor(m / 60);
  const rest = m % 60;
  return h === 0 ? `${m} m` : rest === 0 ? `${h} h` : `${h} h ${rest} m`;
}

/** "Pauses in 42 m" for a lifetime, "Pauses after 30 m idle" when only idle copies pause. */
export function lifetimeLabel(life: CopyLifetime, now: number): string {
  if (life.expiresAt !== null) {
    const left = life.expiresAt - now;
    return left <= 0 ? 'Pausing now' : `Pauses in ${minutes(Math.ceil(left / MINUTE))}`;
  }
  return `Pauses after ${minutes(life.idleMinutes ?? 0)} idle`;
}

/** The longer explanation, for a tooltip. */
export function lifetimeDetail(life: CopyLifetime, now: number): string {
  const parts: string[] = [];
  if (life.expiresAt !== null) {
    parts.push(`Pauses at ${new Date(life.expiresAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}`);
  }
  if (life.idleMinutes) parts.push(`pauses after ${minutes(life.idleMinutes)} without answers or console use`);
  if (life.expiresAt !== null && life.extendMinutes) {
    parts.push(life.extensionsLeft > 0
      ? `can be extended by ${minutes(life.extendMinutes)} ${life.extensionsLeft === 1 ? 'once more' : `${life.extensionsLeft} more times`}`
      : 'no extends left');
  }
  const text = parts.join('; ');
  return `${text.charAt(0).toUpperCase()}${text.slice(1)}. Progress is kept.`;
}

/**
 * Toasts for the viewer's own copy: one about five minutes before each automatic pause, and one when it
 * was paused. Remembers what it said, so a check every few seconds says each thing once.
 */
export class LifetimeWarnings {
  private readonly warned = new Set<string>();
  private readonly running = new Set<string>();

  check(tracker: LabTracker | null | undefined, now: number): string[] {
    if (!tracker?.id) return [];
    const name = tracker.labStarted?.name ?? 'The environment';
    const status = environmentStatus(tracker);
    if (status === 'PAUSED' && tracker.autoPauseReason && this.running.delete(tracker.id)) {
      return [`${name}: ${tracker.autoPauseReason}. Progress is kept.`];
    }
    if (status !== 'RUNNING') {
      this.running.delete(tracker.id);
      return [];
    }
    this.running.add(tracker.id);
    const life = copyLifetime(tracker);
    const next = life ? nextPause(life) : null;
    if (!life || !next) return [];
    const left = next.at - now;
    const key = `${tracker.id}:${next.kind}:${next.at}`;
    if (left <= 0 || left > WARN_BEFORE_MS || this.warned.has(key)) return [];
    this.warned.add(key);
    const inTime = minutes(Math.ceil(left / MINUTE));
    if (next.kind === 'idle') return [`${name} pauses in ${inTime} unless someone works in it.`];
    return [canExtend(life) ? `${name} pauses in ${inTime}. Extend it to keep working.` : `${name} pauses in ${inTime}. Progress is kept.`];
  }
}
