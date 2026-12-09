import { toLocalInput } from '../../../core/time';
import { AuthorRoom, DEFAULT_PREPARE_LEAD_MINUTES, RoomRules } from './authoring.service';

export type ClockMode = 'none' | 'times' | 'duration';

/** A lab's rules as the editor holds them: times as datetime-local values in the browser's time zone. */
export interface RulesDraft {
  clock: ClockMode;
  opens: string;
  closes: string;
  /** "Open for N minutes or hours from now". */
  amount: number | null;
  unit: 'minutes' | 'hours';
  freeze: string;
  /** Answers per player per minute; null or 0 is no limit. */
  rate: number | null;
  /** Start the lab at opens-at and stop it at closes-at. */
  autoRun: boolean;
  /** Minutes before opening that the saved roster is prepared. */
  prepareLead: number | null;
}

type RoomClock = Pick<AuthorRoom, 'opensAt' | 'closesAt' | 'freezeAt' | 'answersPerMinute'> & Partial<Pick<AuthorRoom, 'autoRun' | 'prepareLeadMinutes'>>;

export const DEFAULT_ANSWERS_PER_MINUTE = 10;

export function rulesDraft(room: RoomClock | null | undefined): RulesDraft {
  const timed = !!room?.opensAt || !!room?.closesAt;
  return {
    clock: timed ? 'times' : 'none',
    opens: toLocalInput(room?.opensAt ?? null),
    closes: toLocalInput(room?.closesAt ?? null),
    amount: 60,
    unit: 'minutes',
    freeze: toLocalInput(room?.freezeAt ?? null),
    rate: room ? room.answersPerMinute ?? 0 : DEFAULT_ANSWERS_PER_MINUTE,
    autoRun: room?.autoRun ?? true,
    prepareLead: room?.prepareLeadMinutes ?? DEFAULT_PREPARE_LEAD_MINUTES,
  };
}

/** The lab's own start and stop, sent beside the rules. */
export function runFrom(draft: RulesDraft): { autoRun: boolean; prepareLeadMinutes: number } {
  return { autoRun: draft.autoRun, prepareLeadMinutes: Math.round(draft.prepareLead ?? 0) };
}

function iso(local: string): string | null {
  if (!local) return null;
  const date = new Date(local);
  return Number.isNaN(date.getTime()) ? null : date.toISOString();
}

/** What the API stores. "Open for" starts now, so it is worked out at save time. */
export function rulesFrom(draft: RulesDraft, now = Date.now()): RoomRules {
  const rate = draft.rate && draft.rate > 0 ? Math.round(draft.rate) : 0;
  const freezeAt = iso(draft.freeze);
  if (draft.clock === 'duration') {
    const minutes = (draft.amount ?? 0) * (draft.unit === 'hours' ? 60 : 1);
    return { opensAt: new Date(now).toISOString(), closesAt: new Date(now + minutes * 60_000).toISOString(), freezeAt, answersPerMinute: rate };
  }
  if (draft.clock === 'times') {
    return { opensAt: iso(draft.opens), closesAt: iso(draft.closes), freezeAt, answersPerMinute: rate };
  }
  return { opensAt: null, closesAt: null, freezeAt, answersPerMinute: rate };
}

/** Why the rules cannot be saved, or null. */
export function rulesProblem(draft: RulesDraft): string | null {
  if (draft.clock === 'times') {
    if (!draft.opens && !draft.closes) return 'Set when the lab opens or closes, or pick No time limit.';
    if (draft.opens && draft.closes && new Date(draft.closes) <= new Date(draft.opens)) return 'The lab has to close after it opens.';
  }
  if (draft.clock === 'duration' && !((draft.amount ?? 0) > 0)) return 'Say how long the lab stays open.';
  if (draft.rate !== null && (draft.rate < 0 || draft.rate > 600)) return 'Answers per minute is 0 for no limit, or up to 600.';
  if (draft.prepareLead !== null && !(Number.isInteger(draft.prepareLead) && draft.prepareLead >= 0 && draft.prepareLead <= 240)) {
    return 'Prepare the roster 0 to 240 minutes before the lab opens.';
  }
  return null;
}

/** Whether the draft would change what the lab has. */
export function rulesChanged(draft: RulesDraft, room: Parameters<typeof rulesDraft>[0]): boolean {
  if (draft.clock === 'duration') return true;
  const saved = rulesDraft(room);
  const rate = (value: number | null) => (value && value > 0 ? value : 0);
  const clockChanged = draft.clock === 'none'
    ? saved.clock !== 'none'
    : draft.opens !== saved.opens || draft.closes !== saved.closes;
  return clockChanged || draft.freeze !== saved.freeze || rate(draft.rate) !== rate(saved.rate)
    || draft.autoRun !== saved.autoRun || (draft.prepareLead ?? 0) !== (saved.prepareLead ?? 0);
}
