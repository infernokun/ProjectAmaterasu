import { ErrorHandler, Injectable } from '@angular/core';
import { NavigationError } from '@angular/router';

const RELOADED_AT_KEY = 'amaterasu.staleReloadAt';
const RELOAD_AT_MOST_EVERY_MS = 60_000;

/** A lazy part of the app could not be fetched: after a deploy its old file is gone. */
export function isChunkLoadError(error: unknown): boolean {
  const message = error instanceof Error ? `${error.name} ${error.message}` : String(error ?? '');
  return /Failed to fetch dynamically imported module|error loading dynamically imported module|Importing a module script failed|ChunkLoadError|Loading chunk [\w-]+ failed/i
    .test(message);
}

/**
 * Loads the new version once, going to `url`. A second failure within a minute is left alone, so a
 * file that is really missing cannot cause a reload loop.
 */
export function reloadOnce(url: string, storage: Pick<Storage, 'getItem' | 'setItem'> = sessionStorage,
  go: (url: string) => void = target => window.location.assign(target), now = Date.now()): boolean {
  try {
    const last = Number(storage.getItem(RELOADED_AT_KEY) ?? 0);
    if (last && now - last < RELOAD_AT_MOST_EVERY_MS) return false;
    storage.setItem(RELOADED_AT_KEY, String(now));
  } catch {
    return false;
  }
  go(url);
  return true;
}

/** For withNavigationErrorHandler: a page whose code is gone after a deploy reloads into the new version. */
export function reloadOnStaleNavigation(event: NavigationError): void {
  if (isChunkLoadError(event.error)) reloadOnce(event.url);
}

/** Same for lazy code loaded outside routing (the console, the editor). */
@Injectable()
export class StaleAppErrorHandler extends ErrorHandler {
  override handleError(error: unknown): void {
    const cause = (error as { rejection?: unknown })?.rejection ?? error;
    if (isChunkLoadError(cause) && reloadOnce(window.location.href)) return;
    super.handleError(error);
  }
}
