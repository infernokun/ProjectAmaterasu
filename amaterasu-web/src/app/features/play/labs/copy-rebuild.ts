import { HttpErrorResponse } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { errorMessage } from '../../../core/http-error';
import { ApiResponse } from '../../../models/api-response.model';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { ConfirmOptions } from '../../../shared/ui/confirm-dialog.component';
import { PlayApiService } from '../data/play-api.service';
import { EnvironmentActionResult } from '../data/play.models';

/** The copy a rebuild names: from a copy row, or from a player's detail. */
export interface RebuildTarget {
  target: string;
  label: string;
  server?: string | null;
  /** Accounts that work in it, from a copy row. */
  members?: number;
  /** Or who works in it, from a player's detail. */
  usedBy?: string;
}

/** The confirm step for a rebuild: exactly what goes and what stays. */
export function rebuildConfirm(copy: RebuildTarget): ConfirmOptions {
  const where = copy.server ? ` on ${copy.server}` : '';
  const who = copy.target === 'shared' ? ' Everyone in this lab works in it.'
    : copy.usedBy ? ` Used by ${copy.usedBy}.`
    : copy.members ? ` ${copy.members} ${copy.members === 1 ? 'person works' : 'people work'} in it.` : '';
  return {
    title: `Rebuild ${copy.label}?`,
    message: `${copy.label} is destroyed and started again fresh from its images and templates${where}. Scores and answers stay; `
      + `anything changed inside the copy is lost.${who}`,
    confirmLabel: 'Rebuild',
    icon: 'refresh',
  };
}

/** Rebuilds a copy after the confirm step, with a toast either way. */
@Injectable({ providedIn: 'root' })
export class CopyRebuild {
  private readonly api = inject(PlayApiService);
  private readonly confirm = inject(ConfirmService);
  private readonly toast = inject(ToastService);

  /** The result once it ran (a refused one too, when the API sent it), or null when cancelled. busy brackets the request. */
  async run(labId: string, copy: RebuildTarget, busy?: (running: boolean) => void): Promise<EnvironmentActionResult | null> {
    if (await firstValueFrom(this.confirm.open(rebuildConfirm(copy))) !== 'confirm') return null;
    busy?.(true);
    try {
      const result = await firstValueFrom(this.api.environmentAction(labId, 'rebuild', copy.target));
      this.toast.success(`${copy.label}: ${result.message}`);
      return result;
    } catch (error) {
      const body = error instanceof HttpErrorResponse ? (error.error as ApiResponse<EnvironmentActionResult> | null) : null;
      this.toast.show(`${copy.label}: ${errorMessage(error) ?? 'It was not rebuilt. Try again.'}`, 'bad', 6000);
      return body?.data ?? null;
    } finally {
      busy?.(false);
    }
  }
}
