import { LabPhase, RoomOverview } from '../data/play.models';

type Room = RoomOverview['room'];

/** "3 d 4 h", "2 h 14 m", "35 m", "40 s". */
export function shortDuration(ms: number): string {
  const seconds = Math.max(0, Math.ceil(ms / 1000));
  if (seconds < 60) return `${seconds} s`;
  const minutes = Math.ceil(seconds / 60);
  if (minutes < 60) return `${minutes} m`;
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return minutes % 60 ? `${hours} h ${minutes % 60} m` : `${hours} h`;
  const days = Math.floor(hours / 24);
  return hours % 24 ? `${days} d ${hours % 24} h` : `${days} d`;
}

export interface LabClockState {
  phase: LabPhase;
  /** "2 h 14 m left", "Opens in 35 m", "Closed"; empty for a lab without a clock. */
  label: string;
  tone: 'active' | 'warn' | 'off' | 'accent';
}

/** Where the lab's clock is at `now` (epoch ms), worked out from its times rather than the stored phase. */
export function labClock(room: Pick<Room, 'opensAt' | 'closesAt'> | null | undefined, now: number): LabClockState {
  const opens = room?.opensAt ? Date.parse(room.opensAt) : NaN;
  const closes = room?.closesAt ? Date.parse(room.closesAt) : NaN;
  if (!Number.isNaN(opens) && now < opens) {
    return { phase: 'UPCOMING', label: `Opens in ${shortDuration(opens - now)}`, tone: 'accent' };
  }
  if (!Number.isNaN(closes)) {
    if (now >= closes) return { phase: 'CLOSED', label: 'Closed', tone: 'off' };
    const left = closes - now;
    return { phase: 'OPEN', label: `${shortDuration(left)} left`, tone: left < 10 * 60_000 ? 'warn' : 'active' };
  }
  return { phase: 'OPEN', label: '', tone: 'active' };
}

/** How far the viewer's clock is behind the server's, from the overview's serverTime. */
export function clockOffset(serverTime: string | null | undefined, receivedAt = Date.now()): number {
  const server = serverTime ? Date.parse(serverTime) : NaN;
  return Number.isNaN(server) ? 0 : server - receivedAt;
}
