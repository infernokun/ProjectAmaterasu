import { TestBed } from '@angular/core/testing';
import { Subject } from 'rxjs';
import { Announcement } from '../models/announcement.model';
import { AuthService } from '../services/auth.service';
import { WebsocketService } from '../services/websocket.service';
import { ToastService } from '../shared/services/toast.service';
import { FakeAuthService } from '../testing/fake-auth';
import { AnnouncementToaster, plainText } from './announcements';

const announcement = (patch: Partial<Announcement> = {}): Announcement => ({
  id: 'a1', roomId: 'r1', roomName: 'Winter Range', message: 'Break at **noon**, see [the schedule](https://example.test)',
  severity: 'INFO', authorUsername: 'sbell', createdAt: '2026-12-08T10:00:00Z', ...patch,
});

describe('AnnouncementToaster', () => {
  let socket: Subject<unknown>;
  let toast: jasmine.SpyObj<ToastService>;

  beforeEach(() => {
    socket = new Subject();
    toast = jasmine.createSpyObj<ToastService>('ToastService', ['show']);
    const auth = new FakeAuthService();
    auth.signIn({ id: 'u1', username: 'jmorales' }, 'MEMBER');
    TestBed.configureTestingModule({
      providers: [
        { provide: AuthService, useValue: auth },
        { provide: WebsocketService, useValue: { getMessage: () => socket.asObservable() } },
        { provide: ToastService, useValue: toast },
      ],
    });
    TestBed.inject(AnnouncementToaster);
  });

  it('toasts a new announcement as text, longer for important ones', () => {
    socket.next({ type: 'announcement', action: 'posted', announcement: announcement() });
    expect(toast.show).toHaveBeenCalledWith('Announcement in Winter Range: Break at noon, see the schedule', 'info', 6000);

    socket.next({ type: 'announcement', action: 'posted',
      announcement: announcement({ id: 'a2', roomId: null, roomName: null, severity: 'IMPORTANT', message: 'Stop all labs' }) });
    expect(toast.show).toHaveBeenCalledWith('Important announcement: Stop all labs', 'warn', 12000);
  });

  it('stays quiet for deletions and for the author', () => {
    socket.next({ type: 'announcement', action: 'removed', announcement: announcement() });
    socket.next({ type: 'announcement', action: 'posted', announcement: announcement({ authorUsername: 'jmorales' }) });
    socket.next({ type: 'notification', notification: {} });
    expect(toast.show).not.toHaveBeenCalled();
  });
});

describe('plainText', () => {
  it('reads Markdown as one line', () => {
    expect(plainText('# Heads up\n\n- `nmap` is **allowed**\n- see [docs](https://x.test)')).toBe('Heads up nmap is allowed see docs');
  });
});
