import { Injectable, signal } from '@angular/core';
import { LabRunView } from '../../data/play.models';

/** A lab-wide start, pause or stop. */
export type LabRunAction = 'start' | 'pause' | 'stop';

/** Fields a newer API may add to the run while a lab-wide action still works through the copies. */
interface LabRunProgress {
  busy?: unknown;
  stopping?: unknown;
  pausing?: unknown;
  starting?: unknown;
}

function actionOf(value: unknown): LabRunAction | null {
  if (typeof value !== 'string') return null;
  const word = value.toUpperCase();
  if (word.startsWith('STOP')) return 'stop';
  if (word.startsWith('PAUS')) return 'pause';
  if (word.startsWith('START') || word.startsWith('RESUM')) return 'start';
  return null;
}

/** The lab-wide action the server says is still running, or null (also for APIs that do not say). */
export function serverBusy(run: LabRunView | null | undefined): LabRunAction | null {
  if (!run) return null;
  const progress = run as LabRunView & LabRunProgress;
  if (progress.stopping === true) return 'stop';
  if (progress.pausing === true) return 'pause';
  if (progress.starting === true) return 'start';
  return actionOf(progress.busy);
}

/**
 * Lab-wide requests in flight from this tab, by lab (room) id, so every view of the lab on the page (the lab pane,
 * Manage and Live) holds its run buttons back while one runs, not only the view it was pressed in.
 */
@Injectable({ providedIn: 'root' })
export class LabRunBusy {
  private readonly inFlight = signal<Readonly<Record<string, LabRunAction>>>({});

  of(labId: string): LabRunAction | null {
    return this.inFlight()[labId] ?? null;
  }

  begin(labId: string, action: LabRunAction): void {
    this.inFlight.update(all => ({ ...all, [labId]: action }));
  }

  end(labId: string, action: LabRunAction): void {
    this.inFlight.update(({ [labId]: current, ...rest }) => (current === action ? rest : { ...rest, ...(current ? { [labId]: current } : {}) }));
  }
}
