import { TestBed } from '@angular/core/testing';
import { Subject, of } from 'rxjs';
import { RoomsStore } from '../../../core/stores/rooms.store';
import { AuthService } from '../../../services/auth.service';
import { WebsocketService } from '../../../services/websocket.service';
import { FakeAuthService } from '../../../testing/fake-auth';
import { PlayApiService } from '../data/play-api.service';
import { ChallengeView, RoomOverview } from '../data/play.models';
import { ChallengeDetailComponent } from './challenge-detail.component';
import { RoomPlayStore } from './room-play.store';

const question = (id = 'q1'): ChallengeView => ({
  id, title: 'Find the flag', category: 'Web', difficulty: 'EASY', points: 50, author: null, maxAttempts: null, solves: 0,
  state: 'OPEN', releaseDate: null, expirationDate: null, description: 'Look around', attachments: [],
  hints: [{ id: 'h1', number: 1, cost: 10, unlockAfterAttempts: 0, unlocked: false, text: null, usedAt: null }],
  attempts: 0, solved: false, solvedAt: null, solvedByTeammates: [],
});

describe('ChallengeDetailComponent', () => {
  async function render() {
    const overview = {
      room: { id: 'r1', name: 'Web', environmentMode: 'NONE', teamCredit: 'SEE_TEAMMATES', facilitators: [] },
      me: { points: 0, rank: 1, solved: 0, teamId: null, teamName: null }, challenges: [question()], environment: null, files: [],
    } as unknown as RoomOverview;
    const api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['overview']);
    api.overview.and.returnValue(of(overview));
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
    const fixture = TestBed.createComponent(ChallengeDetailComponent);
    fixture.componentRef.setInput('challenge', question());
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
    return fixture;
  }

  const button = (el: HTMLElement, label: string) =>
    [...el.querySelectorAll('button')].find(b => b.textContent?.trim() === label) as HTMLButtonElement | undefined;

  it('keeps a half-typed answer and an open hint prompt when the lab reloads the same question', async () => {
    const fixture = await render();
    const el: HTMLElement = fixture.nativeElement;
    const input = el.querySelector<HTMLInputElement>('#flag-in')!;
    input.value = 'flag{half';
    input.dispatchEvent(new Event('input'));
    button(el, 'Unlock')!.click();
    fixture.detectChanges();
    expect(button(el, 'Cancel')).toBeDefined();

    fixture.componentRef.setInput('challenge', { ...question(), solves: 3 });
    fixture.detectChanges();
    expect(el.querySelector<HTMLInputElement>('#flag-in')!.value).toBe('flag{half');
    expect(button(el, 'Cancel')).toBeDefined();

    fixture.componentRef.setInput('challenge', question('q2'));
    fixture.detectChanges();
    expect(el.querySelector<HTMLInputElement>('#flag-in')!.value).toBe('');
    expect(button(el, 'Cancel')).toBeUndefined();
  });
});
