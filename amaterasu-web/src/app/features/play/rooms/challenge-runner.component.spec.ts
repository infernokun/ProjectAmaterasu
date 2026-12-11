import { HttpErrorResponse } from '@angular/common/http';
import { TestBed } from '@angular/core/testing';
import { Subject, of, throwError } from 'rxjs';
import { RoomsStore } from '../../../core/stores/rooms.store';
import { AuthService } from '../../../services/auth.service';
import { WebsocketService } from '../../../services/websocket.service';
import { FakeAuthService } from '../../../testing/fake-auth';
import { PlayApiService } from '../data/play-api.service';
import { ChallengeView, RoomOverview } from '../data/play.models';
import { ChallengeRunnerComponent } from './challenge-runner.component';
import { RoomPlayStore } from './room-play.store';

function question(kind: 'CODE' | 'CHECK'): ChallengeView {
  return {
    id: kind === 'CODE' ? 'get-hero' : 'fixed', title: 'First Contact', category: 'APIs', difficulty: 'EASY', points: 50, author: null,
    maxAttempts: 3, solves: 0, state: 'OPEN', releaseDate: null, expirationDate: null, description: 'GET a hero', attachments: [],
    hints: [], attempts: 0, solved: false, solvedAt: null, solvedByTeammates: [], kind,
    language: kind === 'CODE' ? 'python' : null, starterCode: kind === 'CODE' ? 'import requests\n' : null,
  };
}

describe('ChallengeRunnerComponent', () => {
  let api: jasmine.SpyObj<PlayApiService>;

  async function render(kind: 'CODE' | 'CHECK', last: string | null = null) {
    const overview = {
      room: { id: 'r1', name: 'APIs', environmentMode: 'SHARED', teamCredit: 'SEE_TEAMMATES' },
      me: { points: 0, rank: 1, solved: 0, teamId: null, teamName: null }, challenges: [question(kind)], environment: null, files: [],
    } as unknown as RoomOverview;
    api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['overview', 'run', 'lastCode']);
    api.overview.and.returnValue(of(overview));
    api.lastCode.and.returnValue(of(last));
    const auth = new FakeAuthService();
    auth.signIn({ id: 'u1', username: 'ana' }, 'MEMBER');
    TestBed.configureTestingModule({
      providers: [
        RoomPlayStore,
        { provide: PlayApiService, useValue: api },
        { provide: AuthService, useValue: auth },
        { provide: WebsocketService, useValue: { getMessage: () => new Subject().asObservable() } },
        { provide: RoomsStore, useValue: { setCurrentRoom: () => undefined } },
      ],
    });
    await TestBed.inject(RoomPlayStore).load('r1');
    const fixture = TestBed.createComponent(ChallengeRunnerComponent);
    fixture.componentRef.setInput('challenge', question(kind));
    fixture.componentRef.setInput('canAnswer', true);
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
    return fixture;
  }

  const button = (el: HTMLElement, label: string) =>
    [...el.querySelectorAll('button')].find(b => b.textContent?.includes(label)) as HTMLButtonElement;

  it('opens with the starter code when nothing ran yet', async () => {
    const fixture = await render('CODE');
    expect(fixture.nativeElement.querySelector('textarea').value).toBe('import requests\n');
    expect(api.lastCode).toHaveBeenCalledWith('r1', 'get-hero');
  });

  it('reopens with the last code, runs it and shows the verdict and output', async () => {
    const fixture = await render('CODE', 'print(42)\n');
    const el: HTMLElement = fixture.nativeElement;
    expect(el.querySelector('textarea')!.value).toBe('print(42)\n');
    api.run.and.returnValue(of({ passed: false, message: 'No request to /heroes was made', output: '42\n', durationMs: 900 }));

    button(el, 'Run & submit').click();
    await fixture.whenStable();
    fixture.detectChanges();

    expect(api.run).toHaveBeenCalledWith('r1', 'get-hero', 'print(42)\n');
    expect(el.querySelector('.banner.bad')!.textContent).toContain('No request to /heroes was made');
    expect(el.querySelector('pre.output')!.textContent).toBe('42\n');

    button(el, 'Reset to starter').click();
    fixture.detectChanges();
    expect(el.querySelector('textarea')!.value).toBe('import requests\n');
  });

  it('says when the checker could not judge', async () => {
    const fixture = await render('CODE');
    api.run.and.returnValue(throwError(() => new HttpErrorResponse({ status: 400, error: { message: 'Start your environment first' } })));
    button(fixture.nativeElement, 'Run & submit').click();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('[role=alert]').textContent).toContain('Start your environment first');
  });

  it('checks a CHECK question without code', async () => {
    const fixture = await render('CHECK');
    const el: HTMLElement = fixture.nativeElement;
    expect(el.querySelector('textarea')).toBeNull();
    expect(api.lastCode).not.toHaveBeenCalled();
    api.run.and.returnValue(of({ passed: true, message: 'Config fixed', output: '', durationMs: 300 }));
    button(el, 'Check my work').click();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(api.run).toHaveBeenCalledWith('r1', 'fixed', null);
    expect(el.querySelector('.banner.ok')!.textContent).toContain('Config fixed');
  });

  it('keeps edits and the verdict when the lab reloads the same question', async () => {
    const fixture = await render('CODE');
    const el: HTMLElement = fixture.nativeElement;
    const editor = el.querySelector('textarea')!;
    editor.value = 'print(1)\n';
    editor.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    api.run.and.returnValue(of({ passed: false, message: 'Not quite', output: '1\n', durationMs: 10 }));
    button(el, 'Run & submit').click();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(el.querySelector('.banner.bad')!.textContent).toContain('Not quite');

    // A reload hands in a new object for the same question
    fixture.componentRef.setInput('challenge', { ...question('CODE'), attempts: 1 });
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(el.querySelector('.banner.bad')!.textContent).toContain('Not quite');
    expect(el.querySelector('pre.output')!.textContent).toBe('1\n');
    expect(el.querySelector('textarea')!.value).toBe('print(1)\n');

    // Another question starts clean
    fixture.componentRef.setInput('challenge', { ...question('CODE'), id: 'other' });
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(el.querySelector('.banner.bad')).toBeNull();
    expect(el.querySelector('textarea')!.value).toBe('import requests\n');
  });
});
