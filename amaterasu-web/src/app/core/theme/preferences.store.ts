import { DOCUMENT, computed, effect, inject } from '@angular/core';
import { patchState, signalStore, withComputed, withHooks, withMethods, withState } from '@ngrx/signals';
import { readStorage, writeStorage } from '../storage';
import { SessionStore } from '../stores/session.store';

/** Where a lab opens: the scenario until you have scored there, or always the board, or always the scenario. */
export type LabStart = 'auto' | 'challenges' | 'scenario';

export interface Preferences {
  labStart: LabStart;
  /** The board starts with solved questions hidden. */
  hideSolved: boolean;
  /** No transitions or animations. */
  reduceMotion: boolean;
  /** Folded sections by key, e.g. labs:FAILED or servers:matrix. */
  collapsed: Record<string, boolean>;
}

const DEFAULTS: Preferences = { labStart: 'auto', hideSolved: false, reduceMotion: false, collapsed: {} };
const DEVICE_KEY = 'amaterasu.preferences';
const userKey = (userId: string) => `amaterasu.preferences.${userId}`;

function parse(value: string | null): Partial<Preferences> {
  try {
    const parsed = value ? JSON.parse(value) : null;
    return parsed && typeof parsed === 'object' ? parsed : {};
  } catch {
    return {};
  }
}

function clean(value: Partial<Preferences>): Preferences {
  return {
    labStart: value.labStart === 'challenges' || value.labStart === 'scenario' ? value.labStart : 'auto',
    hideSolved: value.hideSolved === true,
    reduceMotion: value.reduceMotion === true,
    collapsed: value.collapsed && typeof value.collapsed === 'object' ? { ...value.collapsed } : {},
  };
}

/**
 * Small choices that change how pages open and behave, kept per user in this browser like the theme.
 * reduceMotion is applied as data-motion="reduce" on <html>.
 */
export const PreferencesStore = signalStore(
  { providedIn: 'root' },
  withState<Preferences>(() => clean({ ...DEFAULTS, ...parse(readStorage(DEVICE_KEY)) })),
  withComputed(store => ({
    isCollapsed: computed(() => (key: string) => !!store.collapsed()[key]),
  })),
  withMethods((store, session = inject(SessionStore)) => {
    const save = () => {
      const value = JSON.stringify({ labStart: store.labStart(), hideSolved: store.hideSolved(), reduceMotion: store.reduceMotion(),
        collapsed: store.collapsed() });
      writeStorage(DEVICE_KEY, value);
      const userId = session.user()?.id;
      if (userId) writeStorage(userKey(userId), value);
    };
    return {
      set(patch: Partial<Omit<Preferences, 'collapsed'>>): void {
        patchState(store, patch);
        save();
      },
      toggleCollapsed(key: string): void {
        const collapsed = { ...store.collapsed() };
        if (collapsed[key]) delete collapsed[key];
        else collapsed[key] = true;
        patchState(store, { collapsed });
        save();
      },
    };
  }),
  withHooks({
    onInit(store, document = inject(DOCUMENT), session = inject(SessionStore)) {
      // A signed-in user's own choices win over whatever this device used last
      effect(() => {
        const userId = session.user()?.id;
        const saved = userId ? readStorage(userKey(userId)) : null;
        if (saved) patchState(store, clean(parse(saved)));
      });
      effect(() => {
        const root = document.documentElement;
        if (store.reduceMotion()) root.setAttribute('data-motion', 'reduce');
        else root.removeAttribute('data-motion');
      });
    },
  }),
);
