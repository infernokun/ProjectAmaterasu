import { ComponentFixture, TestBed } from '@angular/core/testing';
import { HttpErrorResponse } from '@angular/common/http';
import { Subject, of, throwError } from 'rxjs';
import { AnnouncementsService } from '../../core/services/announcements.service';
import { Announcement } from '../../models/announcement.model';
import { WebsocketService } from '../../services/websocket.service';
import { ConfirmService } from '../services/confirm.service';
import { ToastService } from '../services/toast.service';
import { AnnouncementComposeComponent } from './announcement-compose.component';

const saved = (patch: Partial<Announcement> = {}): Announcement => ({
  id: 'n1', roomId: 'r1', roomName: 'Winter Range', message: 'Flags are case sensitive', severity: 'IMPORTANT', authorUsername: 'dkim',
  createdAt: new Date().toISOString(), ...patch,
});

describe('AnnouncementComposeComponent', () => {
  let fixture: ComponentFixture<AnnouncementComposeComponent>;
  let api: jasmine.SpyObj<AnnouncementsService>;
  let toast: jasmine.SpyObj<ToastService>;
  let confirm: { open: jasmine.Spy };

  async function render(canEveryone = false, existing: Announcement[] = [], roomId: string | null = 'r1') {
    api = jasmine.createSpyObj<AnnouncementsService>('AnnouncementsService', ['list', 'post', 'remove']);
    api.list.and.returnValue(of(existing));
    api.post.and.callFake((room, message, severity) => of(saved({ roomId: room, message, severity })));
    api.remove.and.returnValue(of(undefined));
    toast = jasmine.createSpyObj<ToastService>('ToastService', ['success', 'error']);
    confirm = { open: jasmine.createSpy('open').and.returnValue(of('confirm')) };
    TestBed.configureTestingModule({
      imports: [AnnouncementComposeComponent],
      providers: [
        { provide: AnnouncementsService, useValue: api },
        { provide: WebsocketService, useValue: { getMessage: () => new Subject().asObservable() } },
        { provide: ToastService, useValue: toast },
        { provide: ConfirmService, useValue: confirm },
      ],
    });
    fixture = TestBed.createComponent(AnnouncementComposeComponent);
    fixture.componentRef.setInput('roomId', roomId);
    fixture.componentRef.setInput('roomName', 'Winter Range');
    fixture.componentRef.setInput('canEveryone', canEveryone);
    await settle();
  }

  async function settle() {
    fixture.detectChanges();
    await fixture.whenStable();
    await new Promise(resolve => setTimeout(resolve));
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const button = (text: string) => [...el().querySelectorAll('button')].find(b => b.textContent!.trim() === text)!;
  const postButton = () => el().querySelector<HTMLButtonElement>('button[type=submit]')!;
  const type = async (text: string) => {
    const box = el().querySelector('textarea')!;
    box.value = text;
    box.dispatchEvent(new Event('input'));
    await settle();
  };

  it('posts to the lab, then clears the box and lists it', async () => {
    await render();
    expect(el().querySelector('[aria-label="Send to"]')).toBeNull();
    expect(postButton().disabled).toBeTrue();
    await type('   ');
    expect(postButton().disabled).toBeTrue();

    await type('Flags are case sensitive');
    button('Important').click();
    await settle();
    postButton().click();
    await settle();

    expect(api.post).toHaveBeenCalledWith('r1', 'Flags are case sensitive', 'IMPORTANT');
    expect(toast.success).toHaveBeenCalledWith('Announced in Winter Range');
    expect(el().querySelector('textarea')!.value).toBe('');
    expect(el().querySelector('.recent')!.textContent).toContain('Flags are case sensitive');
  });

  it('lets admins post to everyone', async () => {
    await render(true);
    expect([...el().querySelectorAll('[aria-label="Send to"] button')].map(b => b.textContent!.trim())).toEqual(['This lab', 'Everyone']);
    button('Everyone').click();
    await type('Lunch in ten minutes');
    postButton().click();
    await settle();
    expect(api.post).toHaveBeenCalledWith(null, 'Lunch in ten minutes', 'INFO');
    expect(toast.success).toHaveBeenCalledWith('Announced to everyone');
  });

  it('posts to everyone when there is no lab', async () => {
    await render(true, [], null);
    expect(el().querySelector('[aria-label="Send to"]')).toBeNull();
    await type('Maintenance at six');
    postButton().click();
    await settle();
    expect(api.post).toHaveBeenCalledWith(null, 'Maintenance at six', 'INFO');
  });

  it('keeps the text when posting fails', async () => {
    await render();
    api.post.and.returnValue(throwError(() => new HttpErrorResponse({ status: 403, error: { message: 'Access denied' } })));
    await type('Hello');
    postButton().click();
    await settle();
    expect(toast.error).toHaveBeenCalled();
    expect(el().querySelector('textarea')!.value).toBe('Hello');
  });

  it("deletes recent ones; site-wide ones only for admins", async () => {
    const existing = [saved({ id: 'lab', message: 'In the lab' }), saved({ id: 'all', roomId: null, message: 'To all' })];
    await render(false, existing);
    const deletes = () => el().querySelectorAll<HTMLButtonElement>('.recent button');
    expect(deletes().length).toBe(1);
    deletes()[0].click();
    await settle();
    expect(confirm.open).toHaveBeenCalled();
    expect(api.remove).toHaveBeenCalledWith('lab');
    expect(el().querySelector('.recent')!.textContent).not.toContain('In the lab');

    TestBed.resetTestingModule();
    await render(true, existing);
    expect(deletes().length).toBe(2);
  });
});
