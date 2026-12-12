import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { Subject, of } from 'rxjs';
import { RoomsStore } from '../../../core/stores/rooms.store';
import { AuthService } from '../../../services/auth.service';
import { WebsocketService } from '../../../services/websocket.service';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { FakeAuthService } from '../../../testing/fake-auth';
import { PlayApiService } from '../data/play-api.service';
import { EnvironmentView, LabCard, RoomOverview } from '../data/play.models';
import { LabsPage } from './labs.page';

describe('LabsPage', () => {
  let fixture: ComponentFixture<LabsPage>;
  let api: jasmine.SpyObj<PlayApiService>;
  let messages: Subject<unknown>;

  const env = (mode: 'SHARED' | 'PER_TEAM', canControl: boolean): EnvironmentView => ({
    labId: 'def', labName: 'Box', labType: 'VIRTUAL_MACHINE', mode, status: 'NOT_RUNNING', trackerId: null, tracker: null,
    copyLabel: mode === 'SHARED' ? 'Shared copy' : 'Solo copy', canControl, note: null, copiesRunning: 0, copies: [],
  });
  const card = (id: string, mode: 'NONE' | 'SHARED' | 'PER_TEAM', canRun: boolean): LabCard => ({
    id, name: `Lab ${id}`, summary: '', environmentMode: mode, environment: mode === 'NONE' ? null : env(mode, canRun),
    questionCount: 2, playerCount: 0, points: 0, solved: 0, canRun, teamId: null, teamName: null,
  });

  async function render(cards: LabCard[], role = 'MEMBER') {
    api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['cards', 'environmentAction', 'labEnvironment', 'overview']);
    messages = new Subject();
    api.cards.and.returnValue(of(cards));
    const auth = new FakeAuthService();
    auth.signIn({ id: 'u1' }, role);
    TestBed.configureTestingModule({
      imports: [LabsPage],
      providers: [
        provideRouter([]),
        { provide: PlayApiService, useValue: api },
        { provide: AuthService, useValue: auth },
        { provide: ConfirmService, useValue: { open: () => of('confirm') } },
        { provide: WebsocketService, useValue: { getMessage: () => messages.asObservable() } },
        { provide: RoomsStore, useValue: { setCurrentRoom: jasmine.createSpy('setCurrentRoom') } },
      ],
    });
    fixture = TestBed.createComponent(LabsPage);
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const labelsIn = (name: string) => [...el().querySelectorAll(`article[aria-label="${name}"] .btn`)].map(b => b.textContent!.trim());

  it('groups labs into Active, Not running and Failed, and remembers a folded group', async () => {
    localStorage.removeItem('amaterasu.preferences');
    localStorage.removeItem('amaterasu.preferences.u1');
    const running = card('r', 'SHARED', false);
    running.environment = { ...running.environment!, status: 'RUNNING', trackerId: 't1', tracker: { id: 't1', labStatus: 'ACTIVE' } };
    const failed = card('f', 'SHARED', false);
    failed.environment = { ...failed.environment!, status: 'FAILED', trackerId: 't2', tracker: { id: 't2', labStatus: 'FAILED' } };
    await render([card('n', 'SHARED', false), running, failed, card('c', 'NONE', false)]);
    const groups = () => [...el().querySelectorAll('.lab-group')].map(g => ({
      name: g.querySelector('h2')!.textContent!.trim(), labs: [...g.querySelectorAll('article')].map(a => a.getAttribute('aria-label')),
    }));
    expect(groups()).toEqual([
      { name: 'Active', labs: ['Lab r', 'Lab c'] },
      { name: 'Not running', labs: ['Lab n'] },
      { name: 'Failed', labs: ['Lab f'] },
    ]);
    const failedToggle = [...el().querySelectorAll<HTMLButtonElement>('.group-toggle')].find(b => b.textContent!.includes('Failed'))!;
    failedToggle.click();
    fixture.detectChanges();
    expect(failedToggle.getAttribute('aria-expanded')).toBe('false');
    expect(groups()[2].labs).toEqual([]);
    expect(JSON.parse(localStorage.getItem('amaterasu.preferences.u1')!).collapsed).toEqual({ 'labs:failed': true });
    localStorage.removeItem('amaterasu.preferences');
    localStorage.removeItem('amaterasu.preferences.u1');
  });

  it("files a running lab the player has not joined under Active, with a nudge to join", async () => {
    const open = card('j', 'PER_TEAM', false);
    open.environment = { ...open.environment!, labState: 'RUNNING', joined: false };
    const paused = card('p', 'PER_TEAM', false);
    paused.environment = { ...paused.environment!, labState: 'PAUSED', joined: false };
    await render([open, paused, card('s', 'PER_TEAM', false)]);
    const badge = (name: string) => el().querySelector(`article[aria-label="${name}"] app-status-badge`)!.textContent!.trim();
    expect(badge('Lab j')).toBe('Running · Join');
    expect(badge('Lab p')).toBe('Paused');
    expect(badge('Lab s')).toBe('Not running');
    const active = [...el().querySelectorAll('.lab-group')].find(g => g.querySelector('h2')!.textContent!.includes('Active'))!;
    expect([...active.querySelectorAll('article')].map(a => a.getAttribute('aria-label'))).toEqual(['Lab j', 'Lab p']);
  });

  it('gives members Open lab and Scoreboard only: no Join and no lifecycle controls', async () => {
    await render([card('a', 'SHARED', false), card('b', 'PER_TEAM', false), card('c', 'NONE', false)]);
    for (const name of ['Lab a', 'Lab b', 'Lab c']) {
      expect(labelsIn(name)).toEqual(['Open lab', 'Scoreboard']);
    }
    expect(el().textContent).not.toMatch(/\bJoin\b/);
  });

  it('gives those who run a lab a quick Start for a shared environment and Manage for team copies', async () => {
    await render([card('a', 'SHARED', true), card('b', 'PER_TEAM', true), card('c', 'NONE', true)], 'ADMIN');
    expect(labelsIn('Lab a')).toEqual(['Open lab', 'Scoreboard', 'Start']);
    expect(labelsIn('Lab b')).toEqual(['Open lab', 'Scoreboard', 'Manage']);
    expect(labelsIn('Lab c')).toEqual(['Open lab', 'Scoreboard']);

    api.environmentAction.and.returnValue(of({ successful: true, message: 'Environment started', environment: null }));
    ([...el().querySelectorAll<HTMLButtonElement>('article[aria-label="Lab a"] .btn')].find(b => b.textContent!.includes('Start')))!.click();
    await fixture.whenStable();
    expect(api.environmentAction).toHaveBeenCalledWith('a', 'start', 'shared');
  });

  describe('live updates', () => {
    const flush = async () => {
      for (let i = 0; i < 10; i++) await Promise.resolve();
      fixture.detectChanges();
    };
    const activity = (roomId: string, userId?: string) => messages.next({ type: 'roomActivity', roomId, ...(userId ? { userId } : {}) });

    beforeEach(() => jasmine.clock().install());
    afterEach(() => jasmine.clock().uninstall());

    it("reads the viewer's own numbers for the lab they answered in", async () => {
      await render([card('a', 'PER_TEAM', false), card('b', 'PER_TEAM', false)]);
      api.overview.and.returnValue(of({ me: { points: 300, solved: 1 }, playerCount: 4, environment: env('PER_TEAM', false) } as unknown as RoomOverview));
      activity('a', 'u1');
      await flush();
      expect(api.overview).toHaveBeenCalledOnceWith('a');
      expect(api.cards).toHaveBeenCalledTimes(1);
      expect(el().querySelector('article[aria-label="Lab a"]')!.textContent).toContain('1 of 2 solved');
      expect(el().querySelector('article[aria-label="Lab a"]')!.textContent).toContain('4 players');
    });

    it("reads a lab's environment when the lab itself changes", async () => {
      await render([card('a', 'SHARED', false)]);
      api.labEnvironment.and.returnValue(of({ ...env('SHARED', false), status: 'RUNNING', labState: 'RUNNING' } as EnvironmentView));
      activity('a');
      await flush();
      expect(api.labEnvironment).toHaveBeenCalledOnceWith('a');
      expect(api.overview).not.toHaveBeenCalled();
    });

    it("leaves others' answers to one slow reload of the list", async () => {
      await render([card('a', 'PER_TEAM', false), card('b', 'PER_TEAM', false)]);
      for (let i = 0; i < 50; i++) activity(i % 2 ? 'a' : 'b', `p${i}`);
      await flush();
      expect(api.labEnvironment).not.toHaveBeenCalled();
      expect(api.overview).not.toHaveBeenCalled();
      expect(api.cards).toHaveBeenCalledTimes(1);
      jasmine.clock().tick(29_000);
      await flush();
      expect(api.cards).toHaveBeenCalledTimes(1);
      jasmine.clock().tick(12_000);
      await flush();
      expect(api.cards).toHaveBeenCalledTimes(2);
      jasmine.clock().tick(60_000);
      await flush();
      expect(api.cards).toHaveBeenCalledTimes(2);
    });

    it('waits for a hidden page to be shown before reading the list again', async () => {
      await render([card('a', 'PER_TEAM', false)]);
      const visibility = spyOnProperty(document, 'visibilityState').and.returnValue('hidden');
      activity('a', 'p2');
      jasmine.clock().tick(41_000);
      await flush();
      expect(api.cards).toHaveBeenCalledTimes(1);
      visibility.and.returnValue('visible');
      document.dispatchEvent(new Event('visibilitychange'));
      jasmine.clock().tick(41_000);
      await flush();
      expect(api.cards).toHaveBeenCalledTimes(2);
    });

    it('reads the whole list again after the socket reconnects', async () => {
      await render([card('a', 'PER_TEAM', false)]);
      messages.next({ type: 'resync' });
      await flush();
      expect(api.cards).toHaveBeenCalledTimes(2);
    });
  });

  describe('categories', () => {
    const clear = () => {
      localStorage.removeItem('amaterasu.preferences');
      localStorage.removeItem('amaterasu.preferences.u1');
    };
    beforeEach(clear);
    afterEach(clear);

    const tagged = (id: string, ...categories: string[]) => ({ ...card(id, 'NONE', false), categories });
    const labs = () => [...el().querySelectorAll('article')].map(a => a.getAttribute('aria-label'));
    const chip = (label: string) => [...el().querySelectorAll<HTMLButtonElement>('.cat-filter .pick')]
      .find(b => b.textContent!.trim().startsWith(label + ' '))!;
    const click = (label: string) => {
      chip(label).click();
      fixture.detectChanges();
    };
    const all = [tagged('a', 'Web', 'Crypto'), tagged('b', 'crypto'), tagged('c', 'Forensics'), tagged('d')];

    it('offers All and each category the labs use once, with counts, and shows them on the cards', async () => {
      await render(all);
      const chips = [...el().querySelectorAll<HTMLButtonElement>('.cat-filter .pick')];
      expect(chips.map(b => b.textContent!.replace(/\s+/g, ' ').trim())).toEqual(['All 4 labs', 'Crypto 2 labs', 'Forensics 1 lab', 'Web 1 lab']);
      expect(chips.map(b => b.getAttribute('aria-pressed'))).toEqual(['true', 'false', 'false', 'false']);
      expect(el().querySelector('.cat-filter')!.getAttribute('role')).toBe('group');
      expect([...el().querySelectorAll('article[aria-label="Lab a"] .cats li')].map(li => li.textContent!.trim())).toEqual(['Web', 'Crypto']);
      expect(el().querySelector('article[aria-label="Lab d"] .cats')).toBeNull();
    });

    it('hides the filter when no lab has a category', async () => {
      await render([card('a', 'NONE', false)]);
      expect(el().querySelector('.cat-filter')).toBeNull();
    });

    it('shows labs in any picked category, with the name search, and All clears the pick', async () => {
      await render(all);
      click('Crypto');
      expect(labs()).toEqual(['Lab a', 'Lab b']);
      expect(chip('Crypto').getAttribute('aria-pressed')).toBe('true');
      expect(chip('All').getAttribute('aria-pressed')).toBe('false');

      click('Forensics');
      expect(labs()).toEqual(['Lab a', 'Lab b', 'Lab c']);

      const search = el().querySelector<HTMLInputElement>('input[type="search"]')!;
      search.value = 'Lab b';
      search.dispatchEvent(new Event('input'));
      fixture.detectChanges();
      expect(labs()).toEqual(['Lab b']);
      search.value = '';
      search.dispatchEvent(new Event('input'));
      fixture.detectChanges();

      click('Crypto');
      expect(labs()).toEqual(['Lab c']);
      click('All');
      expect(labs()).toEqual(['Lab a', 'Lab b', 'Lab c', 'Lab d']);
      expect(chip('All').getAttribute('aria-pressed')).toBe('true');
    });

    it('remembers the pick for the user and ignores categories no lab uses any more', async () => {
      await render(all);
      click('Web');
      click('Forensics');
      expect(JSON.parse(localStorage.getItem('amaterasu.preferences.u1')!).labCategories).toEqual(['web', 'forensics']);

      TestBed.resetTestingModule();
      localStorage.setItem('amaterasu.preferences.u1', JSON.stringify({ labCategories: ['forensics', 'retired'] }));
      await render(all);
      expect(labs()).toEqual(['Lab c']);
      expect(chip('Forensics').getAttribute('aria-pressed')).toBe('true');

      TestBed.resetTestingModule();
      localStorage.setItem('amaterasu.preferences.u1', JSON.stringify({ labCategories: ['retired'] }));
      await render(all);
      expect(labs()).toEqual(['Lab a', 'Lab b', 'Lab c', 'Lab d']);
      expect(chip('All').getAttribute('aria-pressed')).toBe('true');
    });

    it('says when no lab is in the picked categories and clears the filters from there', async () => {
      await render(all);
      click('Forensics');
      const search = el().querySelector<HTMLInputElement>('input[type="search"]')!;
      search.value = 'Lab a';
      search.dispatchEvent(new Event('input'));
      fixture.detectChanges();
      expect(labs()).toEqual([]);
      expect(el().querySelector('app-empty-state')!.textContent).toContain('No labs in these categories');

      [...el().querySelectorAll<HTMLButtonElement>('app-empty-state button')].find(b => b.textContent!.trim() === 'Clear filters')!.click();
      fixture.detectChanges();
      expect(labs()).toEqual(['Lab a', 'Lab b', 'Lab c', 'Lab d']);
      expect(search.value).toBe('');
      expect(JSON.parse(localStorage.getItem('amaterasu.preferences.u1')!).labCategories).toEqual([]);
    });
  });
});
