import { HttpErrorResponse } from '@angular/common/http';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { of, throwError } from 'rxjs';
import { LabStatus } from '../../../enums/lab-status.enum';
import { LabType } from '../../../enums/lab-type.enum';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { ConsoleService } from './console.service';
import { ServiceTerminalComponent, terminalClosed } from './service-terminal.component';
import { Xterm, XTERM_LOADER } from './terminal';

class FakeTerminal implements Xterm {
  cols = 100;
  rows = 30;
  readonly written: (string | Uint8Array)[] = [];
  parent: HTMLElement | null = null;
  private dataListener: ((data: string) => void) | null = null;
  readonly focus = jasmine.createSpy('focus');
  readonly dispose = jasmine.createSpy('dispose');
  open(parent: HTMLElement) { this.parent = parent; }
  write(data: string | Uint8Array) { this.written.push(data); }
  writeln(data: string) { this.written.push(data + '\r\n'); }
  onData(listener: (data: string) => void) { this.dataListener = listener; return { dispose: () => undefined }; }
  onResize() { return { dispose: () => undefined }; }
  loadAddon() { /* fit comes separately */ }
  type(data: string) { this.dataListener?.(data); }
  text() { return this.written.map(chunk => typeof chunk === 'string' ? chunk : new TextDecoder().decode(chunk)).join(''); }
}

class FakeSocket extends EventTarget {
  readyState = 0;
  binaryType = 'arraybuffer';
  readonly sent: string[] = [];
  send(data: string) { this.sent.push(data); }
  open() {
    this.readyState = WebSocket.OPEN;
    this.dispatchEvent(new Event('open'));
  }
  receive(data: string | ArrayBuffer) { this.dispatchEvent(new MessageEvent('message', { data })); }
  close(code = 1000, reason = '') {
    this.readyState = WebSocket.CLOSED;
    this.dispatchEvent(Object.assign(new Event('close'), { code, reason }));
  }
}

describe('ServiceTerminalComponent', () => {
  let fixture: ComponentFixture<ServiceTerminalComponent>;
  let consoles: jasmine.SpyObj<ConsoleService>;
  let terminal: FakeTerminal;
  let socket: FakeSocket;
  const fit = jasmine.createSpyObj('FitAddon', ['fit']);
  const tracker = new LabTracker({
    id: 'lt1', labStatus: LabStatus.ACTIVE, labStarted: { name: 'Pivot (Docker)', labType: LabType.DOCKER_COMPOSE },
    services: [{ name: 'lt1-bastion-1', service: 'bastion', state: 'running' }],
  });

  async function render(open = of({ sessionId: 's1', path: '/socket-handler/terminal/s1', service: 'bastion', user: 'player' })) {
    terminal = new FakeTerminal();
    socket = new FakeSocket();
    consoles = jasmine.createSpyObj<ConsoleService>('ConsoleService', ['openTerminal', 'connectTerminal']);
    consoles.openTerminal.and.returnValue(open);
    consoles.connectTerminal.and.returnValue(socket as unknown as WebSocket);
    TestBed.configureTestingModule({
      imports: [ServiceTerminalComponent],
      providers: [
        { provide: ConsoleService, useValue: consoles },
        { provide: XTERM_LOADER, useValue: () => Promise.resolve({ create: () => ({ terminal, fit }) }) },
      ],
    });
    fixture = TestBed.createComponent(ServiceTerminalComponent);
    fixture.componentRef.setInput('tracker', tracker);
    fixture.componentRef.setInput('service', 'bastion');
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;

  it('opens a one-time terminal through the relay, sends its size and keystrokes, and shows the output', async () => {
    await render();
    expect(consoles.openTerminal).toHaveBeenCalledWith('lt1', 'bastion');
    expect(consoles.connectTerminal).toHaveBeenCalledWith('/socket-handler/terminal/s1');
    expect(terminal.parent).toBe(el().querySelector('[data-testid="terminal-screen"]') as HTMLElement);
    expect(el().textContent).toContain('as player');

    socket.open();
    fixture.detectChanges();
    expect(el().textContent).toContain('Connected');
    expect(JSON.parse(socket.sent[0])).toEqual({ type: 'resize', cols: 100, rows: 30 });
    expect(terminal.focus).toHaveBeenCalled();

    terminal.type('ls\r');
    expect(socket.sent[1]).toBe('ls\r');
    socket.receive(new TextEncoder().encode('player@bastion:~$ ').buffer as ArrayBuffer);
    expect(terminal.text()).toContain('player@bastion:~$ ');
  });

  it('keeps the shell when a live update brings a new object for the same copy', async () => {
    await render();
    socket.open();
    fixture.componentRef.setInput('tracker', new LabTracker({ ...tracker, extensionsUsed: 1 }));
    fixture.detectChanges();
    await fixture.whenStable();
    expect(consoles.openTerminal).toHaveBeenCalledTimes(1);
    expect(el().textContent).toContain('Connected');

    fixture.componentRef.setInput('tracker', new LabTracker({ ...tracker, id: 'lt2' }));
    fixture.detectChanges();
    await fixture.whenStable();
    expect(consoles.openTerminal).toHaveBeenCalledWith('lt2', 'bastion');
  });

  it('says the shell exited when the agent reports it', async () => {
    await render();
    socket.open();
    socket.receive('{"type": "exit", "code": 0}');
    socket.close(1000);
    fixture.detectChanges();
    expect(el().textContent).toContain('Disconnected');
    expect(el().querySelector('[data-testid="terminal-reason"]')!.textContent).toBe('The shell exited.');
    expect(terminal.text()).not.toContain('exit');
  });

  it('gives the API\'s reason when the terminal is refused', async () => {
    await render(throwError(() => new HttpErrorResponse({ status: 403,
      error: { message: 'Players get a terminal on the lab\'s bastion, bastion, only.' } })));
    expect(el().textContent).toContain('Terminal not available');
    expect(el().textContent).toContain('Players get a terminal on the lab\'s bastion, bastion, only.');
    expect(consoles.connectTerminal).not.toHaveBeenCalled();
  });

  it('names the agent\'s and the relay\'s close codes', () => {
    expect(terminalClosed(4404, '', null)).toBe("That part of the lab isn't running.");
    expect(terminalClosed(4500, '', null)).toBe("The terminal couldn't start.");
    expect(terminalClosed(4401, '', null)).toContain('expired');
    expect(terminalClosed(1000, '', 2)).toBe('The shell exited with code 2.');
    expect(terminalClosed(1006, '', null)).toBe('The connection to the API dropped.');
  });
});
