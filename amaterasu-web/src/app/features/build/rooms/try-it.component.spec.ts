import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';
import { provideRouter } from '@angular/router';
import { Subject, of } from 'rxjs';
import { WebsocketService } from '../../../services/websocket.service';
import { ToastService } from '../../../shared/services/toast.service';
import { AuthoringService, TryItView, TryQuestion } from './authoring.service';
import { TryItComponent, tryCounter } from './try-it.component';

const question = (id: string, patch: Partial<TryQuestion> = {}): TryQuestion => ({
  id, title: id, kind: 'FLAG', tryable: true, why: null, ticked: false, tickedAt: null, tickedBy: null, ...patch,
});

const view = (patch: Partial<TryItView> = {}): TryItView => ({
  roomId: 'r1', environmentId: 'env1', environmentName: 'Linux box', labType: 'DOCKER_COMPOSE', needsCopy: true, blocked: null,
  copy: null, questions: [question('Who logged in'), question('Fix it', { kind: 'CHECK' })], answered: 0, tryable: 2, ...patch,
});

const runningCopy = {
  trackerId: 't1', target: 'test:c1', status: 'RUNNING' as const, server: 'dock-a', expiresAt: '2026-12-14T12:00:00Z', stale: false,
  terminal: true, bastionService: 'bastion',
  login: { username: 'player', password: 'pw', address: '192.168.20.12', port: 22005, bastion: 'bastion' },
  tracker: { id: 't1', labStatus: 'ACTIVE', labStarted: { id: 'env1', name: 'Linux box', labType: 'DOCKER_COMPOSE' },
    dockerBastion: { name: 'bastion', accessAddress: '192.168.20.12', accessPort: 22005, labSubnet: '10.200.4.0/24', username: 'player' } },
};

describe('TryItComponent', () => {
  let fixture: ComponentFixture<TryItComponent>;
  let api: jasmine.SpyObj<AuthoringService>;
  const el = () => fixture.nativeElement as HTMLElement;
  const button = (text: string) => [...el().querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent!.trim() === text);

  async function render(initial: TryItView) {
    api.tryIt.and.returnValue(of(initial));
    fixture = TestBed.createComponent(TryItComponent);
    fixture.componentRef.setInput('roomId', 'r1');
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
  }

  async function settle() {
    await fixture.whenStable();
    fixture.detectChanges();
  }

  beforeEach(() => {
    api = jasmine.createSpyObj<AuthoringService>('AuthoringService', ['tryIt', 'startTestCopy', 'stopTestCopy', 'tryAnswer']);
    TestBed.configureTestingModule({
      imports: [TryItComponent],
      providers: [
        provideRouter([]),
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: AuthoringService, useValue: api },
        { provide: WebsocketService, useValue: { getMessage: () => new Subject() } },
        { provide: ToastService, useValue: jasmine.createSpyObj<ToastService>('ToastService', ['success', 'error', 'show', 'info']) },
      ],
    });
  });

  it('counts the questions answered in a test copy', () => {
    expect(tryCounter({ answered: 12, tryable: 20 })).toBe('12 of 20 questions answered in a test copy');
    expect(tryCounter({ answered: 0, tryable: 1 })).toBe('0 of 1 question answered in a test copy');
  });

  it('without an environment, ticks questions by answering them with no copy', async () => {
    await render(view({ environmentId: null, environmentName: null, labType: null, needsCopy: false,
      questions: [question('Who logged in'), question('Fix it', { kind: 'CHECK', tryable: false, why: "Can't be tried here yet: it needs a Docker environment with the agent" })],
      tryable: 1 }));
    expect(el().querySelector('[data-testid="try-reason"]')!.textContent).toContain('This lab has no environment.');
    const start = el().querySelector<HTMLButtonElement>('.start-copy')!;
    expect(start.disabled).toBeTrue();
    expect(start.title).toBe('This lab has no environment');
    expect(el().querySelector('[data-question="Fix it"] .why')!.textContent).toContain("Can't be tried here yet");
    expect(el().querySelector('[data-question="Fix it"] input')).toBeNull();
    expect(el().querySelector('[data-testid="try-counter"]')!.textContent!.trim()).toBe('0 of 1 question answered in a test copy');

    const input = el().querySelector<HTMLInputElement>('[data-question="Who logged in"] input')!;
    expect(input.disabled).toBeFalse();
    input.value = 'analyst';
    input.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    api.tryAnswer.and.returnValue(of({ correct: true, message: 'Correct', output: null,
      question: question('Who logged in', { ticked: true, tickedAt: '2026-12-14T10:00:00Z', tickedBy: 'aokafor' }) }));
    button('Check')!.click();
    await settle();

    expect(api.tryAnswer).toHaveBeenCalledWith('r1', 'Who logged in', 'analyst', null);
    expect(el().querySelector('[data-question="Who logged in"]')!.classList).toContain('ticked');
    expect(el().querySelector('[data-question="Who logged in"] .result')!.textContent).toContain('Correct. Ticked.');
    expect(el().querySelector('[data-testid="try-counter"]')!.textContent!.trim()).toBe('1 of 1 question answered in a test copy');
  });

  it('disables everything with the reason while the machines are not built', async () => {
    await render(view({ blocked: 'Build the machines first' }));
    expect(el().querySelector('[data-testid="try-reason"]')!.textContent).toContain('Build the machines first');
    expect(el().querySelector('[data-testid="try-reason"] a')!.textContent).toContain('Open Linux box');
    expect(el().querySelector<HTMLButtonElement>('.start-copy')!.disabled).toBeTrue();
    expect(el().querySelector<HTMLInputElement>('[data-question="Who logged in"] input')!.disabled).toBeTrue();
    expect(button('Check my work')!.disabled).toBeTrue();
    expect(el().querySelector('[data-testid="answer-reason"]')!.textContent).toContain('Build the machines first');
  });

  it('starts the test copy, shows its login and terminal, and stops it', async () => {
    await render(view());
    expect(el().querySelector('[data-testid="answer-reason"]')!.textContent).toContain('Start your test copy first');
    expect(el().querySelector('app-lab-access')).toBeNull();

    api.startTestCopy.and.returnValue(of({ successful: true, message: 'Your test copy is running', view: view({ copy: runningCopy }) }));
    button('Start test copy')!.click();
    await settle();

    expect(api.startTestCopy).toHaveBeenCalledWith('r1');
    expect(el().querySelector('app-status-badge')!.textContent).toContain('Running');
    expect(el().textContent).toContain('dock-a');
    expect(el().querySelector('app-lab-access')!.textContent).toContain('ssh -p 22005 player@192.168.20.12');
    expect(el().querySelector('.open-terminal')!.textContent!.trim()).toBe('Open terminal');
    expect(el().querySelector('[data-testid="answer-reason"]')).toBeNull();
    expect(button('Check my work')!.disabled).toBeFalse();

    api.tryAnswer.and.returnValue(of({ correct: false, message: 'Still broken', output: '',
      question: question('Fix it', { kind: 'CHECK' }) }));
    button('Check my work')!.click();
    await settle();
    expect(api.tryAnswer).toHaveBeenCalledWith('r1', 'Fix it', null, null);
    expect(el().querySelector('[data-question="Fix it"] .result')!.textContent).toContain('Still broken');

    api.stopTestCopy.and.returnValue(of({ successful: true, message: 'Your test copy was stopped',
      view: view({ copy: { ...runningCopy, status: 'NOT_RUNNING', server: null, login: null } }) }));
    button('Stop test copy')!.click();
    await settle();
    expect(api.stopTestCopy).toHaveBeenCalledWith('r1');
    expect(el().querySelector('app-lab-access')).toBeNull();
    expect(button('Start test copy')).toBeTruthy();
  });

  it('says plainly when no server has room, without waiting', async () => {
    await render(view());
    api.startTestCopy.and.returnValue(of({ successful: false, message: 'No server has room for a test copy right now.', view: view() }));
    button('Start test copy')!.click();
    await settle();
    expect(el().querySelector('.copy-box [role="status"].s-bad')!.textContent).toContain('No server has room for a test copy right now.');
  });
});
