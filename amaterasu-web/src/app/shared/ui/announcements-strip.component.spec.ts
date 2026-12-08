import { ComponentFixture, TestBed } from '@angular/core/testing';
import { Subject, of } from 'rxjs';
import { DISMISSED_KEY } from '../../core/announcements';
import { AnnouncementsService } from '../../core/services/announcements.service';
import { Announcement } from '../../models/announcement.model';
import { WebsocketService } from '../../services/websocket.service';
import { ConfirmService } from '../services/confirm.service';
import { ToastService } from '../services/toast.service';
import { AnnouncementsStripComponent } from './announcements-strip.component';

const minutesAgo = (minutes: number) => new Date(Date.now() - minutes * 60_000).toISOString();

const item = (id: string, minutes: number, patch: Partial<Announcement> = {}): Announcement => ({
  id, roomId: 'r1', roomName: 'Winter Range', message: `Message **${id}**`, severity: 'INFO', authorUsername: 'sbell',
  createdAt: minutesAgo(minutes), ...patch,
});

describe('AnnouncementsStripComponent', () => {
  let fixture: ComponentFixture<AnnouncementsStripComponent>;
  let socket: Subject<unknown>;
  let api: jasmine.SpyObj<AnnouncementsService>;
  let confirm: { open: jasmine.Spy };

  beforeEach(() => localStorage.removeItem(DISMISSED_KEY));
  afterEach(() => localStorage.removeItem(DISMISSED_KEY));

  async function render(items: Announcement[], inputs: { roomId?: string | null; canManage?: boolean; canManageAll?: boolean } = {}) {
    socket = new Subject();
    api = jasmine.createSpyObj<AnnouncementsService>('AnnouncementsService', ['list', 'remove']);
    api.list.and.returnValue(of(items));
    api.remove.and.returnValue(of(undefined));
    confirm = { open: jasmine.createSpy('open').and.returnValue(of('confirm')) };
    TestBed.configureTestingModule({
      imports: [AnnouncementsStripComponent],
      providers: [
        { provide: AnnouncementsService, useValue: api },
        { provide: WebsocketService, useValue: { getMessage: () => socket.asObservable() } },
        { provide: ConfirmService, useValue: confirm },
        { provide: ToastService, useValue: jasmine.createSpyObj<ToastService>('ToastService', ['success', 'error']) },
      ],
    });
    fixture = TestBed.createComponent(AnnouncementsStripComponent);
    fixture.componentRef.setInput('roomId', inputs.roomId === undefined ? 'r1' : inputs.roomId);
    fixture.componentRef.setInput('canManage', inputs.canManage ?? false);
    fixture.componentRef.setInput('canManageAll', inputs.canManageAll ?? false);
    await settle();
  }

  async function settle() {
    fixture.detectChanges();
    await fixture.whenStable();
    await new Promise(resolve => setTimeout(resolve));
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const shown = () => [...el().querySelectorAll('.item .msg')].map(node => node.textContent!.trim());
  const button = (text: string) => [...el().querySelectorAll('button')].find(b => b.textContent!.trim() === text);

  it('shows the latest one, and the rest behind "n more"', async () => {
    await render([item('b', 30), item('a', 5), item('c', 60)]);
    expect(api.list).toHaveBeenCalledWith('r1');
    expect(shown()).toEqual(['Message a']);
    button('2 more')!.click();
    await settle();
    expect(shown()).toEqual(['Message a', 'Message b', 'Message c']);
    button('Show less')!.click();
    await settle();
    expect(shown()).toEqual(['Message a']);
  });

  it('renders nothing without announcements', async () => {
    await render([]);
    expect(el().querySelector('section')).toBeNull();
  });

  it('hides a dismissed one in this browser, also after a reload', async () => {
    await render([item('a', 5), item('b', 30)]);
    (el().querySelector('[aria-label="Dismiss this announcement"]') as HTMLButtonElement).click();
    await settle();
    expect(shown()).toEqual(['Message b']);
    expect(JSON.parse(localStorage.getItem(DISMISSED_KEY)!)).toEqual(['a']);

    TestBed.resetTestingModule();
    await render([item('a', 5), item('b', 30)]);
    expect(shown()).toEqual(['Message b']);
    expect(button('1 more')).toBeUndefined();
  });

  it('lets info ones go after a day and keeps important ones until dismissed', async () => {
    await render([item('old-info', 25 * 60), item('old-important', 3 * 24 * 60, { severity: 'IMPORTANT' })]);
    expect(shown()).toEqual(['Message old-important']);
    expect(el().querySelector('.item.important')).not.toBeNull();
    expect(el().textContent).toContain('Important · sbell');
  });

  it("takes posts and deletions from the socket, for this lab and everyone's only", async () => {
    await render([item('a', 5)]);
    socket.next({ type: 'announcement', action: 'posted', announcement: item('other', 0, { roomId: 'r2' }) });
    await settle();
    expect(shown()).toEqual(['Message a']);

    socket.next({ type: 'announcement', action: 'posted', announcement: item('all', 0, { roomId: null, roomName: null }) });
    await settle();
    expect(shown()).toEqual(['Message all']);
    expect(el().textContent).toContain('to everyone');

    socket.next({ type: 'announcement', action: 'removed', announcement: item('all', 0, { roomId: null }) });
    await settle();
    expect(shown()).toEqual(['Message a']);
  });

  it('shows only site-wide ones when it has no lab', async () => {
    await render([item('all', 5, { roomId: null })], { roomId: null });
    expect(api.list).toHaveBeenCalledWith(null);
    socket.next({ type: 'announcement', action: 'posted', announcement: item('lab', 0) });
    await settle();
    expect(shown()).toEqual(['Message all']);
  });

  it('offers delete to staff only, and deletes after confirming', async () => {
    const deleteButtons = () => el().querySelectorAll<HTMLButtonElement>('[aria-label="Delete this announcement for everyone"]');
    await render([item('a', 5), item('all', 10, { roomId: null })]);
    button('1 more')!.click();
    await settle();
    expect(deleteButtons().length).toBe(0);

    TestBed.resetTestingModule();
    await render([item('a', 5), item('all', 10, { roomId: null })], { canManage: true });
    button('1 more')!.click();
    await settle();
    // A lab's facilitator deletes the lab's own, not the site-wide one
    expect(deleteButtons().length).toBe(1);
    deleteButtons()[0].click();
    await settle();
    expect(confirm.open).toHaveBeenCalled();
    expect(api.remove).toHaveBeenCalledWith('a');
    expect(shown()).toEqual(['Message all']);

    TestBed.resetTestingModule();
    await render([item('all', 10, { roomId: null })], { canManageAll: true });
    expect(deleteButtons().length).toBe(1);
  });

  it('keeps it when the delete is cancelled', async () => {
    await render([item('a', 5)], { canManage: true });
    confirm.open.and.returnValue(of('cancel'));
    (el().querySelector('[aria-label="Delete this announcement for everyone"]') as HTMLButtonElement).click();
    await settle();
    expect(api.remove).not.toHaveBeenCalled();
    expect(shown()).toEqual(['Message a']);
  });
});
