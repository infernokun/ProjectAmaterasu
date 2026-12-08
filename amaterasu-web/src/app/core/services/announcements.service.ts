import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable, map } from 'rxjs';
import { Announcement, AnnouncementSeverity } from '../../models/announcement.model';
import { ApiResponse } from '../../models/api-response.model';
import { EnvironmentService } from '../../services/environment.service';

/** Staff announcements: a lab's (with the site-wide ones) or the site-wide ones alone. */
@Injectable({ providedIn: 'root' })
export class AnnouncementsService {
  private readonly http = inject(HttpClient);
  private readonly env = inject(EnvironmentService);

  private get base(): string {
    return this.env.settings?.restUrl ?? '';
  }

  /** roomId null: site-wide only. */
  list(roomId: string | null): Observable<Announcement[]> {
    const url = roomId ? `${this.base}/room/${roomId}/announcements` : `${this.base}/announcements`;
    return this.http.get<ApiResponse<Announcement[]>>(url).pipe(map(response => response.data ?? []));
  }

  /** roomId null: to everyone (admins only). */
  post(roomId: string | null, message: string, severity: AnnouncementSeverity): Observable<Announcement> {
    const url = roomId ? `${this.base}/room/${roomId}/announcements` : `${this.base}/announcements`;
    return this.http.post<ApiResponse<Announcement>>(url, { message, severity }).pipe(map(response => response.data));
  }

  remove(id: string): Observable<void> {
    return this.http.delete<ApiResponse<void>>(`${this.base}/announcements/${id}`).pipe(map(() => undefined));
  }
}
