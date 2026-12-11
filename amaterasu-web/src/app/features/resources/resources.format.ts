import { StatusTone } from '../../shared/lab-status';

export type MeterLevel = 'ok' | 'warn' | 'bad' | 'off';

/** "0.25", "1.5", "12": cores with no more digits than they need. */
export function cores(value: number | null | undefined): string {
  if (value == null) return '—';
  if (value === 0) return '0';
  if (value < 0.01) return '<0.01';
  return value < 10 ? String(Math.round(value * 100) / 100) : String(Math.round(value * 10) / 10);
}

/** "512 MB", "1.5 GB", "800 KB" from bytes, in 1024s as Docker and Proxmox count. */
export function bytes(value: number | null | undefined): string {
  if (value == null) return '—';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let size = value;
  let unit = 0;
  while (size >= 1024 && unit < units.length - 1) {
    size /= 1024;
    unit++;
  }
  const shown = size >= 100 || unit === 0 ? Math.round(size) : Math.round(size * 10) / 10;
  return `${shown} ${units[unit]}`;
}

/** Share of a limit in whole percent, capped at 100; null without a limit. */
export function share(used: number | null | undefined, limit: number | null | undefined): number | null {
  if (used == null || !limit) return null;
  return Math.min(100, Math.round((used / limit) * 100));
}

export function level(pct: number | null): MeterLevel {
  if (pct == null) return 'off';
  return pct >= 90 ? 'bad' : pct >= 70 ? 'warn' : 'ok';
}

/** "45 s", "12 min", "3 h", "2 days". */
export function duration(seconds: number | null | undefined): string {
  if (seconds == null) return '—';
  if (seconds < 60) return `${Math.max(0, Math.round(seconds))} s`;
  if (seconds < 3600) return `${Math.floor(seconds / 60)} min`;
  if (seconds < 86400) return `${Math.floor(seconds / 3600)} h`;
  const days = Math.floor(seconds / 86400);
  return `${days} ${days === 1 ? 'day' : 'days'}`;
}

/** A container's or VM's state as a badge. */
export function unitTone(state: string | null | undefined): StatusTone {
  switch (state) {
    case 'running': return 'active';
    case 'paused': return 'paused';
    case 'restarting': return 'warn';
    case 'dead':
    case 'missing': return 'bad';
    default: return 'off';
  }
}

export function healthTone(health: string | null | undefined): StatusTone {
  return health === 'healthy' ? 'active' : health === 'unhealthy' ? 'bad' : 'work';
}

/** "3 containers", "2 VMs", "2 VMs · 3 containers", or "Nothing deployed". */
export function unitCount(containers: number, vms: number): string {
  const parts = [];
  if (vms) parts.push(`${vms} ${vms === 1 ? 'VM' : 'VMs'}`);
  if (containers) parts.push(`${containers} ${containers === 1 ? 'container' : 'containers'}`);
  return parts.join(' · ') || 'Nothing deployed';
}
