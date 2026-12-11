import { DestroyRef, Injectable, computed, inject, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { filter, firstValueFrom } from 'rxjs';
import { Announcement, AnnouncementSocketMessage, isAnnouncementMessage } from '../models/announcement.model';
import { WebsocketService, isSocketResync } from '../services/websocket.service';
import { ConfirmService } from '../shared/services/confirm.service';
import { ToastService } from '../shared/services/toast.service';
import { AnnouncementsService } from './services/announcements.service';
import { readStorage, writeStorage } from './storage';
import { SessionStore } from './stores/session.store';

export const DISMISSED_KEY = 'amaterasu.dismissedAnnouncements';
const MAX_DISMISSED = 200;
/** Info announcements leave the strip after this; important ones stay until dismissed. */
export const INFO_SHOWN_MS = 24 * 60 * 60 * 1000;

/** Markdown read as one line of text, for toasts. */
export function plainText(markdown: string): string {
  return markdown
    .replace(/!?\[([^\]]*)]\([^)]*\)/g, '$1')
    .replace(/^\s{0,3}(#{1,6}|>|[-*+]|\d+\.)\s+/gm, '')
    .replace(/[*`~]/g, '')
    .replace(/\s+/g, ' ')
    .trim();
}

/** Whether a lab's view (roomId) or the site-wide one (null) shows this announcement. */
export function inScope(announcement: Announcement, roomId: string | null): boolean {
  return announcement.roomId === null || announcement.roomId === undefined || announcement.roomId === roomId;
}

function newestFirst(items: Announcement[]): Announcement[] {
  return [...items].sort((a, b) => b.createdAt.localeCompare(a.createdAt));
}

/** Announcements this browser has dismissed, kept in localStorage. */
@Injectable({ providedIn: 'root' })
export class AnnouncementDismissals {
  private readonly ids = signal<string[]>(parse(readStorage(DISMISSED_KEY)));
  readonly dismissed = computed(() => new Set(this.ids()));

  dismiss(id: string): void {
    if (this.dismissed().has(id)) return;
    const next = [...this.ids(), id].slice(-MAX_DISMISSED);
    this.ids.set(next);
    writeStorage(DISMISSED_KEY, JSON.stringify(next));
  }
}

function parse(value: string | null): string[] {
  try {
    const parsed = JSON.parse(value ?? '[]');
    return Array.isArray(parsed) ? parsed.filter((id): id is string => typeof id === 'string') : [];
  } catch {
    return [];
  }
}

/** Toasts each announcement as it arrives, except to the person who posted it. */
@Injectable({ providedIn: 'root' })
export class AnnouncementToaster {
  private readonly toast = inject(ToastService);
  private readonly session = inject(SessionStore);

  constructor() {
    inject(WebsocketService).getMessage()
      .pipe(filter(isAnnouncementMessage), filter(message => message.action === 'posted'), takeUntilDestroyed())
      .subscribe(({ announcement }) => {
        if (announcement.authorUsername === this.session.username()) return;
        const important = announcement.severity === 'IMPORTANT';
        const where = announcement.roomId ? ` in ${announcement.roomName ?? 'your lab'}` : '';
        const text = plainText(announcement.message);
        const clipped = text.length > 160 ? `${text.slice(0, 159)}…` : text;
        this.toast.show(`${important ? 'Important announcement' : 'Announcement'}${where}: ${clipped}`,
          important ? 'warn' : 'info', important ? 12000 : 6000);
      });
  }
}

/**
 * One view's announcements (a lab's with the site-wide ones, or the site-wide ones alone), loaded
 * once and kept current from the socket. Provide it per component.
 */
@Injectable()
export class AnnouncementList {
  private readonly api = inject(AnnouncementsService);
  private readonly toast = inject(ToastService);
  private readonly confirm = inject(ConfirmService);
  private readonly roomId = signal<string | null | undefined>(undefined);

  readonly items = signal<Announcement[]>([]);
  readonly loaded = signal(false);

  constructor() {
    const socket = inject(WebsocketService).getMessage();
    const destroyRef = inject(DestroyRef);
    socket
      .pipe(filter(isAnnouncementMessage), takeUntilDestroyed(destroyRef))
      .subscribe(message => this.apply(message));
    // Posts and deletions sent while the socket was down were missed
    socket
      .pipe(filter(isSocketResync), takeUntilDestroyed(destroyRef))
      .subscribe(() => void this.refresh());
  }

  async load(roomId: string | null): Promise<void> {
    this.roomId.set(roomId);
    this.loaded.set(false);
    try {
      const items = await firstValueFrom(this.api.list(roomId));
      if (this.roomId() !== roomId) return;
      this.items.set(newestFirst(items));
    } catch {
      if (this.roomId() === roomId) this.items.set([]);
    } finally {
      if (this.roomId() === roomId) this.loaded.set(true);
    }
  }

  // Quietly: the list stays as it is if the reload fails
  private async refresh(): Promise<void> {
    const roomId = this.roomId();
    if (roomId === undefined || !this.loaded()) return;
    try {
      const items = await firstValueFrom(this.api.list(roomId));
      if (this.roomId() === roomId) this.items.set(newestFirst(items));
    } catch {
      // Kept until the next change arrives
    }
  }

  /** Deletes it for everyone, once the viewer confirms. */
  async remove(announcement: Announcement): Promise<boolean> {
    const answer = await firstValueFrom(this.confirm.open({
      title: 'Delete this announcement?',
      message: announcement.roomId ? 'Everyone in the lab stops seeing it.'
        : 'Everyone stops seeing it, in labs and in notifications.',
      confirmLabel: 'Delete',
      icon: 'trash',
    }));
    if (answer !== 'confirm') return false;
    try {
      await firstValueFrom(this.api.remove(announcement.id));
      this.items.update(items => items.filter(item => item.id !== announcement.id));
      this.toast.success('Announcement deleted');
      return true;
    } catch (error) {
      this.toast.error('The announcement could not be deleted.', error);
      return false;
    }
  }

  /** A post from this view, before its socket echo arrives. */
  add(announcement: Announcement): void {
    this.apply({ type: 'announcement', action: 'posted', announcement });
  }

  private apply({ action, announcement }: AnnouncementSocketMessage): void {
    const roomId = this.roomId();
    if (roomId === undefined) return;
    if (action === 'removed') {
      this.items.update(items => items.filter(item => item.id !== announcement.id));
    } else if (inScope(announcement, roomId) && !this.items().some(item => item.id === announcement.id)) {
      this.items.update(items => newestFirst([announcement, ...items]));
    }
  }
}

