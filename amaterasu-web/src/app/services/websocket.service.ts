import { Injectable, InjectionToken, OnDestroy, inject, signal } from '@angular/core';
import { webSocket, WebSocketSubject } from 'rxjs/webSocket';
import { EnvironmentService } from './environment.service';
import { AuthService } from './auth.service';
import { distinctUntilChanged, map, Observable, Subject, Subscription } from 'rxjs';

const RECONNECT_DELAYS_MS = [1000, 2000, 5000, 10000, 20000, 30000];
/** The API sends a heartbeat every 30 s; three missed ones means the connection is dead. */
const STALE_AFTER_MS = 90000;
const WATCH_EVERY_MS = 15000;

/** Sent on getMessage() after a reconnect: whatever arrived during the gap was missed, so reload. */
export interface SocketResyncMessage {
  type: 'resync';
}

export function isSocketResync(message: unknown): message is SocketResyncMessage {
  return !!message && typeof message === 'object' && (message as { type?: unknown }).type === 'resync';
}

/** Lets tests stand in for the browser's WebSocket. */
export const WEBSOCKET_CTOR = new InjectionToken<{ new(url: string, protocols?: string | string[]): WebSocket }>('WEBSOCKET_CTOR');

/** idle: signed out. down: signed in, but the live connection is lost and being retried. */
export type SocketStatus = 'idle' | 'connecting' | 'open' | 'down';

@Injectable({
  providedIn: 'root',
})
export class WebsocketService implements OnDestroy {
  private clientFacingSubject$: Subject<any> = new Subject<any>();
  private socket$?: WebSocketSubject<any>;
  private socketSubscription?: Subscription;
  private userSubscription: Subscription;
  private reconnectTimer?: ReturnType<typeof setTimeout>;
  private watchTimer?: ReturnType<typeof setInterval>;
  private signedIn = false;
  private attempt = 0;
  private lastHeardAt = 0;
  private missedSomething = false;
  private readonly WebSocketCtor = inject(WEBSOCKET_CTOR, { optional: true }) ?? undefined;
  private readonly wake = () => this.checkAlive(true);

  readonly status = signal<SocketStatus>('idle');

  constructor(
    private environmentService: EnvironmentService,
    private authService: AuthService
  ) {
    // The handshake needs an access token, so connect only while signed in
    this.userSubscription = this.authService.user$.pipe(
      map(user => user?.id),
      distinctUntilChanged()
    ).subscribe(userId => {
      this.signedIn = !!userId;
      this.disconnect();
      this.missedSomething = false;
      this.attempt = 0;
      if (this.signedIn) {
        this.startWatching();
        this.connect();
      } else {
        this.stopWatching();
        this.status.set('idle');
      }
    });
  }

  ngOnDestroy(): void {
    this.userSubscription.unsubscribe();
    this.stopWatching();
    this.disconnect();
  }

  /** Socket messages other than heartbeats, plus a resync message after each reconnect. */
  public getMessage(): Observable<any> {
    return this.clientFacingSubject$.asObservable();
  }

  public getSubject(): Subject<any> {
    return this.clientFacingSubject$;
  }

  public disconnect(): void {
    clearTimeout(this.reconnectTimer);
    const socket = this.socket$;
    // Cleared first, so this socket's own close event is not taken for a dropped connection
    this.socket$ = undefined;
    this.socketSubscription?.unsubscribe();
    socket?.complete();
  }

  private connect(): void {
    clearTimeout(this.reconnectTimer);
    if (!this.signedIn) {
      return;
    }
    const token = this.authService.getAccessToken();
    const decoded = token ? this.authService.decodeToken(token) : null;
    if (token && decoded && !this.authService.isTokenCloseToExpiry(decoded)) {
      this.open(token);
      return;
    }
    // An expired token would fail every handshake: refresh first (a refused refresh signs out)
    this.authService.refreshSession().subscribe(outcome => {
      const fresh = this.authService.getAccessToken();
      if (!this.signedIn || this.socket$) return;
      if (outcome === 'ok' && fresh) {
        this.open(fresh);
      } else if (outcome === 'unreachable') {
        this.missedSomething = true;
        this.status.set('down');
        this.scheduleReconnect();
      }
    });
  }

  private open(token: string): void {
    if (this.status() !== 'down') this.status.set('connecting');
    const socket: WebSocketSubject<any> = webSocket({
      url: `${this.baseUrl()}/socket-handler/update?access_token=${encodeURIComponent(token)}`,
      WebSocketCtor: this.WebSocketCtor,
      openObserver: { next: () => this.opened(socket) },
      closeObserver: { next: () => this.dropped(socket) },
    });
    this.socket$ = socket;
    this.lastHeardAt = Date.now();
    this.socketSubscription = socket.subscribe({
      next: (message) => {
        if (socket !== this.socket$) return;
        this.lastHeardAt = Date.now();
        if (!(message && message.type === 'heartbeat')) {
          this.clientFacingSubject$.next(message);
        }
      },
      error: () => this.dropped(socket)
    });
  }

  private opened(socket: WebSocketSubject<any>): void {
    if (socket !== this.socket$) return;
    this.attempt = 0;
    this.lastHeardAt = Date.now();
    this.status.set('open');
    if (this.missedSomething) {
      this.missedSomething = false;
      this.clientFacingSubject$.next({ type: 'resync' } satisfies SocketResyncMessage);
    }
  }

  private dropped(socket: WebSocketSubject<any>): void {
    if (socket !== this.socket$) return;
    this.socket$ = undefined;
    this.socketSubscription?.unsubscribe();
    this.missedSomething = true;
    this.status.set('down');
    this.scheduleReconnect();
  }

  // Back-off with jitter, so a room full of browsers does not reconnect in lockstep after a restart
  private scheduleReconnect(): void {
    clearTimeout(this.reconnectTimer);
    if (!this.signedIn) {
      return;
    }
    const delay = RECONNECT_DELAYS_MS[Math.min(this.attempt++, RECONNECT_DELAYS_MS.length - 1)];
    this.reconnectTimer = setTimeout(() => this.connect(), delay + Math.floor(Math.random() * 1000));
  }

  private startWatching(): void {
    if (this.watchTimer) return;
    this.watchTimer = setInterval(() => this.checkAlive(false), WATCH_EVERY_MS);
    window.addEventListener('online', this.wake);
    document.addEventListener('visibilitychange', this.wake);
  }

  private stopWatching(): void {
    clearInterval(this.watchTimer);
    this.watchTimer = undefined;
    window.removeEventListener('online', this.wake);
    document.removeEventListener('visibilitychange', this.wake);
  }

  /**
   * A connection that went quiet (laptop asleep, Wi-Fi roam) can look open forever: drop it and
   * reconnect. Back on the network or in view, a lost connection is retried at once.
   */
  checkAlive(woke: boolean): void {
    if (!this.signedIn || (woke && document.hidden)) return;
    const socket = this.socket$;
    if (socket) {
      if (Date.now() - this.lastHeardAt > (woke ? STALE_AFTER_MS / 2 : STALE_AFTER_MS)) {
        this.disconnect();
        this.missedSomething = true;
        this.status.set('down');
        this.attempt = 0;
        this.connect();
      }
    } else if (woke && this.status() === 'down') {
      this.attempt = 0;
      this.connect();
    }
  }

  // Same host as the page unless the environment names one; nginx proxies /socket-handler/ to the API
  private baseUrl(): string {
    const configured = this.environmentService.settings?.websocketUrl;
    if (configured) {
      return configured;
    }
    const scheme = window.location.protocol === 'https:' ? 'wss' : 'ws';
    return `${scheme}://${window.location.host}`;
  }
}
