import { DOCUMENT } from '@angular/common';
import { DestroyRef, Signal, computed, effect, inject, signal, untracked } from '@angular/core';
import { errorMessage } from '../../core/http-error';

export const POLL_MS = 15_000;

/**
 * Loads now and every 15 s while {@code active} is true and the page is visible; a hidden tab or an inactive view
 * stops it, and coming back reloads when the last answer is stale. Create in an injection context.
 */
export class ResourcePoller {
  readonly loading = signal(false);
  readonly error = signal<string | null>(null);
  readonly updatedAt = signal<number | null>(null);
  private readonly now = signal(Date.now());
  /** "updated 4 s ago", "updated 2 min ago". */
  readonly ago = computed(() => {
    const at = this.updatedAt();
    if (at == null) return '';
    const seconds = Math.max(0, Math.round((this.now() - at) / 1000));
    return seconds < 60 ? `updated ${seconds} s ago` : `updated ${Math.floor(seconds / 60)} min ago`;
  });
  private timer: ReturnType<typeof setTimeout> | null = null;
  private clock: ReturnType<typeof setInterval> | null = null;
  private lastRun = 0;
  private running = false;
  /** A refresh asked for while a load ran; it runs as soon as that one ends. */
  private again = false;
  private stopped = false;

  constructor(private readonly load: () => Promise<unknown>, private readonly active: Signal<boolean>,
              private readonly doc: Document, private readonly every = POLL_MS) {
  }

  /** Whether it polls now. */
  get on(): boolean {
    return !this.stopped && this.active() && this.doc.visibilityState !== 'hidden';
  }

  /** Loads now, whatever the timer says; during a load, right after it. */
  refresh(): void {
    this.clearTimer();
    if (this.running) this.again = true;
    else void this.tick();
  }

  sync(): void {
    if (!this.on) {
      this.clearTimer();
      if (this.clock) clearInterval(this.clock);
      this.clock = null;
      return;
    }
    if (!this.clock) {
      this.now.set(Date.now());
      this.clock = setInterval(() => this.now.set(Date.now()), 1000);
    }
    if (this.timer === null && !this.running) {
      const age = Date.now() - this.lastRun;
      this.timer = setTimeout(() => {
        this.timer = null;
        void this.tick();
      }, Math.max(0, this.every - age));
    }
  }

  stop(): void {
    this.stopped = true;
    this.sync();
  }

  private async tick(): Promise<void> {
    if (this.running) return;
    this.running = true;
    this.loading.set(true);
    this.lastRun = Date.now();
    try {
      await this.load();
      this.updatedAt.set(Date.now());
      this.now.set(Date.now());
      this.error.set(null);
    } catch (error) {
      this.error.set(errorMessage(error) ?? 'Check your connection and try again.');
    } finally {
      this.running = false;
      this.loading.set(false);
    }
    if (this.again && !this.stopped) {
      this.again = false;
      void this.tick();
      return;
    }
    this.sync();
  }

  private clearTimer(): void {
    if (this.timer !== null) clearTimeout(this.timer);
    this.timer = null;
  }
}

/** A {@link ResourcePoller} tied to the component: it follows {@code active} and the page's visibility. */
export function resourcePoller(load: () => Promise<unknown>, active: Signal<boolean>): ResourcePoller {
  const doc = inject(DOCUMENT);
  const poller = new ResourcePoller(load, active, doc);
  const onVisibility = () => poller.sync();
  doc.addEventListener('visibilitychange', onVisibility);
  effect(() => {
    active();
    untracked(() => poller.sync());
  });
  inject(DestroyRef).onDestroy(() => {
    doc.removeEventListener('visibilitychange', onVisibility);
    poller.stop();
  });
  return poller;
}
