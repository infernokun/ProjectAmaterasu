import { TestBed, discardPeriodicTasks, fakeAsync, tick } from '@angular/core/testing';
import { BehaviorSubject, of } from 'rxjs';

import { AuthService } from './auth.service';
import { EnvironmentService } from './environment.service';
import { WEBSOCKET_CTOR, WebsocketService } from './websocket.service';

class FakeSocket {
  static all: FakeSocket[] = [];
  onopen: ((event: Event) => void) | null = null;
  onclose: ((event: Partial<CloseEvent>) => void) | null = null;
  onerror: ((event: Event) => void) | null = null;
  onmessage: ((event: { data: string }) => void) | null = null;
  readyState = 0;
  binaryType = '';

  constructor(public url: string) {
    FakeSocket.all.push(this);
  }

  static last(): FakeSocket {
    return FakeSocket.all[FakeSocket.all.length - 1];
  }

  send(): void { }

  open(): void {
    this.readyState = 1;
    this.onopen?.(new Event('open'));
  }

  message(data: unknown): void {
    this.onmessage?.({ data: JSON.stringify(data) });
  }

  close(): void {
    this.drop(true);
  }

  drop(clean = false): void {
    if (this.readyState === 3) return;
    this.readyState = 3;
    this.onclose?.({ wasClean: clean, code: clean ? 1000 : 1006 });
  }
}

describe('WebsocketService', () => {
  let service: WebsocketService;
  let user$: BehaviorSubject<{ id: string } | undefined>;
  let token: string;
  let closeToExpiry: boolean;
  let auth: { user$: BehaviorSubject<{ id: string } | undefined>; getAccessToken: () => string; decodeToken: () => object;
    isTokenCloseToExpiry: () => boolean; refreshSession: jasmine.Spy };
  let received: unknown[];

  beforeEach(() => {
    FakeSocket.all = [];
    user$ = new BehaviorSubject<{ id: string } | undefined>(undefined);
    token = 'token-1';
    closeToExpiry = false;
    auth = {
      user$,
      getAccessToken: () => token,
      decodeToken: () => ({}),
      isTokenCloseToExpiry: () => closeToExpiry,
      refreshSession: jasmine.createSpy('refreshSession').and.callFake(() => {
        token = 'token-2';
        closeToExpiry = false;
        return of('ok');
      }),
    };
    TestBed.configureTestingModule({
      providers: [
        { provide: AuthService, useValue: auth },
        { provide: EnvironmentService, useValue: { settings: { websocketUrl: 'ws://api' } } },
        { provide: WEBSOCKET_CTOR, useValue: FakeSocket },
      ],
    });
    service = TestBed.inject(WebsocketService);
    received = [];
    service.getMessage().subscribe(message => received.push(message));
  });

  afterEach(() => service.ngOnDestroy());

  const signIn = () => user$.next({ id: 'u1' });

  it('connects while signed in, and passes on messages but not heartbeats', () => {
    expect(FakeSocket.all.length).toBe(0);
    signIn();
    expect(FakeSocket.last().url).toBe('ws://api/socket-handler/update?access_token=token-1');
    FakeSocket.last().open();
    expect(service.status()).toBe('open');
    FakeSocket.last().message({ type: 'heartbeat' });
    FakeSocket.last().message({ type: 'roomActivity', roomId: 'r1' });
    expect(received).toEqual([{ type: 'roomActivity', roomId: 'r1' }]);
  });

  it('reconnects after a drop and asks pages to reload', fakeAsync(() => {
    signIn();
    FakeSocket.last().open();
    expect(received).toEqual([]);

    FakeSocket.last().drop();
    expect(service.status()).toBe('down');
    tick(2000);
    expect(FakeSocket.all.length).toBe(2);
    FakeSocket.last().open();
    expect(service.status()).toBe('open');
    expect(received).toEqual([{ type: 'resync' }]);
    discardPeriodicTasks();
  }));

  it('backs off while the server stays away', fakeAsync(() => {
    signIn();
    FakeSocket.last().drop();
    tick(2000);
    FakeSocket.last().drop();
    tick(2000);
    expect(FakeSocket.all.length).toBe(2);
    tick(1000);
    expect(FakeSocket.all.length).toBe(3);
    discardPeriodicTasks();
  }));

  it('replaces a connection that has gone quiet', fakeAsync(() => {
    signIn();
    FakeSocket.last().open();
    tick(60000);
    FakeSocket.last().message({ type: 'heartbeat' });
    tick(60000);
    expect(FakeSocket.all.length).toBe(1);
    tick(45000);
    expect(FakeSocket.all.length).toBe(2);
    FakeSocket.last().open();
    expect(received).toEqual([{ type: 'resync' }]);
    discardPeriodicTasks();
  }));

  it('refreshes an expiring token before reconnecting', fakeAsync(() => {
    signIn();
    FakeSocket.last().open();
    closeToExpiry = true;
    FakeSocket.last().drop();
    tick(2000);
    expect(auth.refreshSession).toHaveBeenCalledTimes(1);
    expect(FakeSocket.last().url).toContain('access_token=token-2');
    discardPeriodicTasks();
  }));

  it('does not reconnect a socket it closed itself when the user changes', fakeAsync(() => {
    signIn();
    FakeSocket.last().open();
    user$.next({ id: 'u2' });
    expect(FakeSocket.all.length).toBe(2);
    tick(60000);
    expect(FakeSocket.all.length).toBe(2);
    user$.next(undefined);
    expect(service.status()).toBe('idle');
    tick(60000);
    expect(FakeSocket.all.length).toBe(2);
  }));
});
