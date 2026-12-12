import { CopyEstimate } from '../data/play.models';

/** "Each copy: 1.5 GB, 2 cores"; null when neither is known. */
export function copyNeedText(estimate: CopyEstimate | null | undefined): string | null {
  if (!estimate) return null;
  const parts = [
    estimate.memoryGb != null ? `${trimNumber(estimate.memoryGb)} GB` : null,
    estimate.cpuCores != null ? `${trimNumber(estimate.cpuCores)} ${estimate.cpuCores === 1 ? 'core' : 'cores'}` : null,
  ].filter(part => part !== null);
  return parts.length ? `Each copy: ${parts.join(', ')}` : null;
}

/** "About 12 more copies fit"; null when it cannot be told. */
export function moreCopiesText(estimate: CopyEstimate | null | undefined): string | null {
  const more = estimate?.moreCopies;
  if (more == null) return null;
  if (more === 0) return 'No more copies fit right now';
  return `About ${more} more ${more === 1 ? 'copy fits' : 'copies fit'}`;
}

function trimNumber(value: number): string {
  return String(Math.round(value * 10) / 10);
}
