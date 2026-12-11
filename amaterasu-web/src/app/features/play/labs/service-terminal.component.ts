import { ChangeDetectionStrategy, Component, DestroyRef, ElementRef, computed, effect, inject, input, signal, untracked, viewChild } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { StatusTone } from '../../../shared/lab-status';
import { IconComponent } from '../../../shared/ui/icon.component';
import { StatusBadgeComponent } from '../../../shared/ui/status-badge.component';
import { ConsoleService } from './console.service';
import { CLOSE_NOT_ALLOWED, ConsoleState, unavailableReason } from './console-state';
import { errorMessage } from '../../../core/http-error';
import { HttpErrorResponse } from '@angular/common/http';
import { Xterm, XtermFit, XTERM_LOADER } from './terminal';

const LOOK: Record<ConsoleState, { tone: StatusTone; label: string }> = {
  connecting: { tone: 'work', label: 'Connecting' },
  connected: { tone: 'active', label: 'Connected' },
  disconnected: { tone: 'off', label: 'Disconnected' },
  unavailable: { tone: 'bad', label: 'Not available' },
};

/** Why the terminal could not open: the API says which service a player may use, or why it is not running. */
export function terminalUnavailable(error: unknown): string {
  if (error instanceof HttpErrorResponse && error.status === 403) {
    const message = errorMessage(error);
    return message && message !== 'Access denied' ? message : 'Only those who work in this copy can open its terminal.';
  }
  return unavailableReason(error).replace('The console', 'The terminal');
}

/** Why a terminal socket closed: the agent's and relay's close codes, else a plain word. */
export function terminalClosed(code: number, reason: string, exitCode: number | null): string {
  if (exitCode !== null) return `The shell exited${exitCode ? ` with code ${exitCode}` : ''}.`;
  if (code === CLOSE_NOT_ALLOWED) return reason || 'This terminal link expired. Reconnect to get a new one.';
  if (code === 4404) return reason || "That part of the lab isn't running.";
  if (code === 4500) return reason || "The terminal couldn't start.";
  if (code === 1006) return 'The connection to the API dropped.';
  return reason || 'The terminal was closed.';
}

/**
 * A shell in one service of a Docker copy, relayed by the API to the server's agent. Players get the bastion,
 * logged in as its user; admins and facilitators any service, as the image's user.
 */
@Component({
  selector: 'app-service-terminal',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [IconComponent, StatusBadgeComponent],
  template: `
    <section class="card flush" [attr.aria-label]="'Terminal in ' + service()">
      <div class="card-head term-head">
        <h2 class="h3 row tight-row"><app-icon name="terminal" size="sm" />{{ service() }}</h2>
        <app-status-badge [tone]="look().tone" [label]="look().label" />
        @if (user()) {
          <span class="small muted">as <span class="mono">{{ user() }}</span></span>
        }
        <span class="grow"></span>
        @if (state() === 'connected') {
          <button type="button" class="btn sm ghost" (click)="disconnect()">Disconnect</button>
        } @else if (state() !== 'connecting') {
          <button type="button" class="btn sm" (click)="reconnect()"><app-icon name="refresh" size="sm" />Reconnect</button>
        }
      </div>
      <div class="frame">
        <div #screen class="term-screen" [class.dim]="state() !== 'connected'" role="application"
             [attr.aria-label]="'Terminal in ' + service()" data-testid="terminal-screen"></div>
        @if (state() !== 'connected') {
          <div class="overlay" [attr.role]="state() === 'unavailable' ? 'alert' : 'status'">
            @if (state() === 'connecting') {
              <app-icon name="spinner" size="lg" [spin]="true" />
              <strong>Opening a shell in {{ service() }}</strong>
            } @else {
              <span class="feed-ico" [class.s-bad]="state() === 'unavailable'"><app-icon [name]="state() === 'unavailable' ? 'alert' : 'terminal'" /></span>
              <strong>{{ state() === 'unavailable' ? 'Terminal not available' : 'Disconnected' }}</strong>
              <span class="small" data-testid="terminal-reason">{{ reason() }}</span>
              <button type="button" class="btn sm primary" (click)="reconnect()"><app-icon name="refresh" size="sm" />{{ state() === 'unavailable' ? 'Try again' : 'Reconnect' }}</button>
            }
          </div>
        }
      </div>
    </section>
  `,
  styles: `
    :host { display: block; }
    .term-head { justify-content: flex-start; gap: 10px; }
    .tight-row { gap: 6px; align-items: center; }
    .grow { flex: 1; }
    /* A terminal is dark in both themes */
    .frame { position: relative; height: clamp(280px, 56vh, 640px); background: #08090b; color: #c9ced6; }
    .term-screen { position: absolute; inset: 0; padding: 8px; }
    .term-screen.dim { opacity: .25; }
    .overlay { position: absolute; inset: 0; display: flex; flex-direction: column; align-items: center; justify-content: center;
      gap: 10px; padding: 24px; text-align: center; }
    .overlay strong { color: #f1f3f5; font-size: 15px; }
    .overlay .small { max-width: 460px; color: #a9b0ba; }
    .overlay .feed-ico { width: 40px; height: 40px; background: rgba(255, 255, 255, .06); color: #c9ced6; }
    .overlay .feed-ico.s-bad { color: #f2555a; }
  `,
})
export class ServiceTerminalComponent {
  private readonly consoles = inject(ConsoleService);
  private readonly loadXterm = inject(XTERM_LOADER);

  readonly tracker = input.required<LabTracker>();
  readonly service = input.required<string>();

  protected readonly state = signal<ConsoleState>('connecting');
  protected readonly reason = signal('');
  protected readonly user = signal('');
  protected readonly look = computed(() => LOOK[this.state()]);

  private readonly screen = viewChild<ElementRef<HTMLDivElement>>('screen');
  // Live updates hand in a new tracker object for the same copy; only a new id opens a new shell
  private readonly trackerId = computed(() => this.tracker().id);
  private terminal: Xterm | null = null;
  private fitter: XtermFit | null = null;
  private socket: WebSocket | null = null;
  private resizeObserver: ResizeObserver | null = null;
  private attempt = 0;

  constructor() {
    effect(() => {
      const id = this.trackerId();
      const service = this.service();
      if (id) untracked(() => this.connect(id, service));
    });
    inject(DestroyRef).onDestroy(() => {
      this.attempt++;
      this.close();
      this.terminal?.dispose();
      this.resizeObserver?.disconnect();
    });
  }

  protected reconnect(): void {
    const id = this.tracker().id;
    if (id) this.connect(id, this.service());
  }

  protected disconnect(): void {
    this.attempt++;
    this.close();
    this.state.set('disconnected');
    this.reason.set('You closed the terminal.');
  }

  private async connect(trackerId: string, service: string): Promise<void> {
    const attempt = ++this.attempt;
    const current = () => attempt === this.attempt;
    this.close();
    this.state.set('connecting');
    this.reason.set('');

    let session;
    try {
      session = await firstValueFrom(this.consoles.openTerminal(trackerId, service));
    } catch (error) {
      if (current()) this.unavailable(terminalUnavailable(error));
      return;
    }
    if (!current()) return;
    this.user.set(session.user);

    let terminal: Xterm;
    try {
      terminal = await this.ensureTerminal();
    } catch {
      if (current()) this.unavailable('The terminal could not be loaded. Reload the page and try again.');
      return;
    }
    if (!current()) return;
    terminal.write('\x1bc');

    const socket = this.consoles.connectTerminal(session.path);
    this.socket = socket;
    let exitCode: number | null = null;
    socket.addEventListener('open', () => {
      if (!current()) return;
      this.state.set('connected');
      this.fitter?.fit();
      this.sendSize();
      terminal.focus();
    });
    socket.addEventListener('message', event => {
      if (!current()) return;
      if (typeof event.data === 'string') {
        try {
          const control = JSON.parse(event.data);
          if (control?.type === 'exit') {
            exitCode = Number(control.code ?? 0);
            return;
          }
        } catch {
          // not a control message
        }
        terminal.write(event.data);
      } else {
        terminal.write(new Uint8Array(event.data as ArrayBuffer));
      }
    });
    socket.addEventListener('close', event => {
      if (this.socket === socket) this.socket = null;
      if (!current()) return;
      this.state.set('disconnected');
      this.reason.set(terminalClosed(event.code, event.reason, exitCode));
    });
  }

  /** One xterm per component, kept across reconnects. */
  private async ensureTerminal(): Promise<Xterm> {
    if (this.terminal) return this.terminal;
    const kit = await this.loadXterm();
    const { terminal, fit } = kit.create();
    const host = this.screen()!.nativeElement;
    terminal.open(host);
    terminal.onData(data => this.send(data));
    terminal.onResize(() => this.sendSize());
    this.terminal = terminal;
    this.fitter = fit;
    fit.fit();
    if (typeof ResizeObserver !== 'undefined') {
      // Hidden while another tab shows; fit again once it has a size
      this.resizeObserver = new ResizeObserver(() => {
        if (host.clientWidth && host.clientHeight) this.fitter?.fit();
      });
      this.resizeObserver.observe(host);
    }
    return terminal;
  }

  private send(data: string): void {
    if (this.socket?.readyState === WebSocket.OPEN) this.socket.send(data);
  }

  private sendSize(): void {
    if (this.terminal) this.send(JSON.stringify({ type: 'resize', cols: this.terminal.cols, rows: this.terminal.rows }));
  }

  private unavailable(reason: string): void {
    this.state.set('unavailable');
    this.reason.set(reason);
  }

  private close(): void {
    const socket = this.socket;
    this.socket = null;
    try {
      socket?.close();
    } catch {
      // already closed
    }
  }
}
