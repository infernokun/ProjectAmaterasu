export type AnnouncementSeverity = 'INFO' | 'IMPORTANT';

/** A message from staff to one lab, or to everyone signed in when roomId is null. */
export interface Announcement {
  id: string;
  roomId: string | null;
  roomName?: string | null;
  /** Markdown. */
  message: string;
  severity: AnnouncementSeverity;
  authorUsername: string;
  /** ISO timestamp. */
  createdAt: string;
}

/** What the API pushes over the socket when an announcement is posted or deleted. */
export interface AnnouncementSocketMessage {
  type: 'announcement';
  action: 'posted' | 'removed';
  announcement: Announcement;
}

export function isAnnouncementMessage(message: unknown): message is AnnouncementSocketMessage {
  return !!message && typeof message === 'object' && (message as { type?: unknown }).type === 'announcement'
    && !!(message as { announcement?: unknown }).announcement;
}

/** Where a site-wide announcement's notification points. */
export function announcementLink(id: string): string {
  return `/home?announcement=${id}`;
}
