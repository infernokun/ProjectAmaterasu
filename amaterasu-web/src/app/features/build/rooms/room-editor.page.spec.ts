import { ComponentFixture, TestBed } from '@angular/core/testing';
import { Router, provideRouter } from '@angular/router';
import { of } from 'rxjs';
import { DifficultyLevel } from '../../../enums/difficulty-level.enum';
import { RoomsStore } from '../../../core/stores/rooms.store';
import { AuthService } from '../../../services/auth.service';
import { FakeAuthService } from '../../../testing/fake-auth';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { AuthorChallenge, AuthoringService, TryItView } from './authoring.service';
import { RoomEditorPage } from './room-editor.page';

const challenge = (id: string, patch: Partial<AuthorChallenge> = {}): AuthorChallenge => ({
  id, kind: 'FLAG', language: null, starterCode: '', checkId: '', roomId: 'r1', labId: null, question: id, category: 'Web', difficultyLevel: DifficultyLevel.EASY, points: 100, maxAttempts: 5,
  description: '', visible: true, releaseDate: '2026-11-04 09:00:00', expirationDate: null, solutionExplanation: '', author: null,
  flags: [{ flag: 'f', caseSensitive: true, surroundWithTag: true, weight: 1 }], hints: [], solveCount: 0, attemptCount: 0, attachments: [], ...patch,
});

const tryView = (answered: number): TryItView => ({
  roomId: 'r1', environmentId: null, environmentName: null, labType: null, needsCopy: false, blocked: null, copy: null,
  questions: [], answered, tryable: 3,
});

describe('RoomEditorPage', () => {
  let fixture: ComponentFixture<RoomEditorPage>;
  let api: jasmine.SpyObj<AuthoringService>;
  const el = () => fixture.nativeElement as HTMLElement;
  let auth: FakeAuthService;

  beforeEach(async () => {
    auth = new FakeAuthService();
    auth.signIn({ id: 'c1', username: 'aokafor' }, 'CREATOR');
    api = jasmine.createSpyObj<AuthoringService>('AuthoringService', [
      'room', 'adminScenario', 'challenges', 'players', 'facilitators', 'facilitatorCandidates', 'setFacilitators', 'reorder', 'labs', 'categories', 'update', 'files',
      'updateRoom', 'testAnswer', 'machineHost', 'createMachineEnvironment', 'tryIt',
    ]);
    api.tryIt.and.returnValue(of(tryView(0)));
    api.files.and.returnValue(of([]));
    api.room.and.returnValue(of({ id: 'r1', name: 'Winter Range 2026', surroundTag: 'AMA{x}', updatedAt: null,
      scenario: '## Situation\nA quiet range.', adminScenario: '', environmentMode: 'NONE' as const, environmentId: null, teamCredit: 'SEE_TEAMMATES' as const, published: true }));
    api.adminScenario.and.returnValue(of(''));
    api.challenges.and.returnValue(of([challenge('SQLi Login Bypass', { labId: 'lab1' }), challenge('Kerberoast'), challenge('Memory Lane', { requires: ['SQLi Login Bypass'] })]));
    api.players.and.returnValue(of(38));
    api.facilitators.and.returnValue(of([{ id: 'u1', username: 'dkim' }]));
    api.facilitatorCandidates.and.returnValue(of([{ id: 'u1', username: 'dkim' }, { id: 'u2', username: 'rhale' }]));
    api.labs.and.returnValue(of([{ id: 'lab1', name: 'Web Exploitation 101', published: true }, { id: 'lab2', name: 'AD Forest', published: false }]));
    api.reorder.and.returnValue(of({}));
    api.categories.and.returnValue(of(['Blue team', 'Web']));
    TestBed.configureTestingModule({
      imports: [RoomEditorPage],
      providers: [
        provideRouter([]),
        { provide: AuthService, useValue: auth },
        { provide: AuthoringService, useValue: api },
        { provide: RoomsStore, useValue: { load: jasmine.createSpy('load') } },
      ],
    });
    fixture = TestBed.createComponent(RoomEditorPage);
    fixture.componentRef.setInput('roomId', 'r1');
    fixture.detectChanges();
    await fixture.whenStable();
    await new Promise(resolve => setTimeout(resolve));
    fixture.detectChanges();
  });

  function goTo(step: string) {
    fixture.componentRef.setInput('step', step);
    fixture.detectChanges();
  }

  it('shows a creator the facilitators without letting them change who runs the lab', () => {
    goTo('teams');
    expect([...el().querySelectorAll('.tag.fac')].map(t => t.textContent!.trim())).toEqual(['dkim']);
    expect(el().querySelector('[aria-label="Remove dkim"]')).toBeNull();
  });

  describe('publishing a draft', () => {
    const draft = { id: 'r1', name: 'Winter Range 2026', surroundTag: 'AMA{x}', updatedAt: null, scenario: '## Situation\nA quiet range.',
      adminScenario: '', environmentMode: 'NONE' as const, environmentId: null, teamCredit: 'SEE_TEAMMATES' as const, published: false };

    async function openPublish(answered: number) {
      api.room.and.returnValue(of(draft));
      api.tryIt.and.returnValue(of(tryView(answered)));
      fixture = TestBed.createComponent(RoomEditorPage);
      fixture.componentRef.setInput('roomId', 'r1');
      fixture.componentRef.setInput('step', 'publish');
      fixture.detectChanges();
      await fixture.whenStable();
      await new Promise(resolve => setTimeout(resolve));
      fixture.detectChanges();
      // The effect that loads Try it runs once the lab is in
      await fixture.whenStable();
      fixture.detectChanges();
    }

    it('warns about questions never answered in a test copy and still publishes', async () => {
      await openPublish(1);
      expect(api.tryIt).toHaveBeenCalledWith('r1');
      expect(el().querySelector('.untried')!.textContent).toContain('2 questions were never answered in a test copy.');
      const publish = el().querySelector<HTMLButtonElement>('.wizard-foot .publish')!;
      expect(publish.textContent!.trim()).toBe('Publish anyway');
      expect(publish.disabled).toBeFalse();

      api.updateRoom.and.returnValue(of({ ...draft, published: true }));
      publish.click();
      await fixture.whenStable();
      expect(api.updateRoom).toHaveBeenCalledWith('r1', { published: true });
    });

    it('says one question in the singular and offers Try it', async () => {
      await openPublish(2);
      expect(el().querySelector('.untried')!.textContent).toContain('1 question was never answered in a test copy.');
      const router = TestBed.inject(Router);
      spyOn(router, 'navigate').and.resolveTo(true);
      [...el().querySelectorAll<HTMLButtonElement>('.untried button')].find(b => b.textContent!.trim() === 'Try them')!.click();
      await fixture.whenStable();
      expect(router.navigate).toHaveBeenCalledWith([], jasmine.objectContaining({ queryParams: { step: 'try' } }));
    });

    it('publishes without a warning once every question was answered', async () => {
      await openPublish(3);
      expect(el().querySelector('.untried')).toBeNull();
      expect(el().querySelector<HTMLButtonElement>('.wizard-foot .publish')!.textContent!.trim()).toBe('Publish lab');
    });
  });

  it('lets an admin remove a facilitator', async () => {
    auth.signIn({ id: 'a1', username: 'root' }, 'ADMIN');
    goTo('teams');
    const tags = el().querySelectorAll('.tag.fac');
    expect([...tags].map(t => t.textContent!.trim())).toEqual(['dkim']);

    api.setFacilitators.and.returnValue(of([]));
    el().querySelector<HTMLButtonElement>('[aria-label="Remove dkim"]')!.click();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(api.setFacilitators).toHaveBeenCalledWith('r1', []);
    expect(el().querySelectorAll('.tag.fac').length).toBe(0);
  });

  it('shows challenges in their order with a grip that moves them with the arrow keys', async () => {
    goTo('questions');
    const titles = () => [...el().querySelectorAll('.drop-list .title')].map(t => t.textContent!.trim());
    expect(titles()).toEqual(['SQLi Login Bypass', 'Kerberoast', 'Memory Lane']);
    expect(el().textContent).toContain('Drag to change the order players see.');

    const grip = el().querySelectorAll<HTMLButtonElement>('.grip')[0];
    expect(grip.getAttribute('aria-label')).toBe('Move SQLi Login Bypass, position 1 of 3');
    grip.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true }));
    await fixture.whenStable();
    fixture.detectChanges();

    expect(api.reorder).toHaveBeenCalledWith('r1', ['Kerberoast', 'SQLi Login Bypass', 'Memory Lane']);
    expect(titles()).toEqual(['Kerberoast', 'SQLi Login Bypass', 'Memory Lane']);
  });

  it('builds machines for the lab in a new environment named after it, coming back here', async () => {
    goTo('environment');
    api.machineHost.and.returnValue(of('dock-a'));
    api.createMachineEnvironment.and.returnValue(of({ id: 'env9', name: 'Winter Range 2026' }));
    const router = TestBed.inject(Router);
    spyOn(router, 'navigate').and.resolveTo(true);
    const build = el().querySelector<HTMLButtonElement>('.build-machines')!;
    expect(build.textContent!.trim()).toBe('Build machines for this lab');
    build.click();
    await fixture.whenStable();
    expect(api.createMachineEnvironment).toHaveBeenCalledWith('Winter Range 2026', 'dock-a');
    expect(router.navigate).toHaveBeenCalledWith(['/build/environments', 'env9'], { queryParams: { room: 'r1' } });
  });

  it('asks for a Docker host before building machines when there is none', async () => {
    goTo('environment');
    api.machineHost.and.returnValue(of(null));
    el().querySelector<HTMLButtonElement>('.build-machines')!.click();
    await fixture.whenStable();
    expect(api.createMachineEnvironment).not.toHaveBeenCalled();
  });

  it('picks the environment the lab runs, marking drafts, and saves it with the scenario', async () => {
    goTo('environment');
    const shared = [...el().querySelectorAll<HTMLButtonElement>('.env-field .seg button')].find(b => b.textContent!.trim() === 'Shared')!;
    shared.click();
    fixture.detectChanges();
    const select = el().querySelector<HTMLSelectElement>('.env-pick')!;
    expect([...select.options].map(o => o.textContent!.trim())).toEqual(['Pick an environment', 'Web Exploitation 101', 'AD Forest (draft)']);
    select.value = 'lab1';
    select.dispatchEvent(new Event('change'));
    fixture.detectChanges();

    api.updateRoom.and.returnValue(of({ id: 'r1', name: 'Winter Range 2026', surroundTag: 'AMA{x}', updatedAt: null,
      scenario: '## Situation\nA quiet range.', adminScenario: '', environmentMode: 'SHARED' as const, environmentId: 'lab1', teamCredit: 'SEE_TEAMMATES' as const, published: true }));
    [...el().querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent!.trim() === 'Save')!.click();
    await fixture.whenStable();
    expect(api.updateRoom).toHaveBeenCalledWith('r1', jasmine.objectContaining({
      environmentMode: 'SHARED', environmentId: 'lab1', scenario: '## Situation\nA quiet range.',
    }));
  });

  const modeButtons = () => [...el().querySelectorAll<HTMLButtonElement>('.env-field .seg button')];

  it('says who may open VM consoles when a shared lab runs an environment with VMs', async () => {
    api.labs.and.returnValue(of([{ id: 'lab1', name: 'Web Exploitation 101', published: true, labType: 'DOCKER_COMPOSE' },
      { id: 'vm1', name: 'AD Forest', published: true, labType: 'VIRTUAL_MACHINE', sharedConsolesForPlayers: false },
      { id: 'vm2', name: 'Pivot Range', published: true, labType: 'MIXED', sharedConsolesForPlayers: true }]));
    await (fixture.componentInstance as any).store.reloadLabs();
    goTo('environment');
    const pick = (id: string) => {
      const select = el().querySelector<HTMLSelectElement>('.env-pick')!;
      select.value = id;
      select.dispatchEvent(new Event('change'));
      fixture.detectChanges();
    };
    const note = () => el().querySelector('.consoles-note')?.textContent ?? null;
    modeButtons().find(b => b.textContent!.trim() === 'Shared')!.click();
    fixture.detectChanges();
    pick('vm1');
    expect(note()).toContain('Machine consoles on the shared copy are for staff only.');
    expect(el().querySelector<HTMLAnchorElement>('.consoles-note a')!.getAttribute('href')).toBe('/build/environments/vm1');
    pick('vm2');
    expect(note()).toContain('Players may open machine consoles on the shared copy.');
    pick('lab1');
    expect(note()).toBeNull();
    pick('vm1');
    modeButtons().find(b => b.textContent!.trim() === 'Own copy per team or player')!.click();
    fixture.detectChanges();
    expect(note()).toBeNull();
  });

  it('offers one owned-copies option with a limit on how many copies run at once', async () => {
    goTo('environment');
    expect(modeButtons().map(b => b.textContent!.trim())).toEqual(['No environment', 'Shared', 'Own copy per team or player']);
    expect(el().querySelector('.copy-limit')).toBeNull();
    modeButtons().find(b => b.textContent!.trim() === 'Own copy per team or player')!.click();
    fixture.detectChanges();
    expect(el().querySelector('.env-field .help')!.textContent).toContain("their team's copy");
    const select = el().querySelector<HTMLSelectElement>('.env-pick')!;
    select.value = 'lab1';
    select.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    const limit = el().querySelector<HTMLInputElement>('.copy-limit')!;
    expect(limit.getAttribute('aria-describedby')).toBe('copy-limit-help');
    expect(el().querySelector('.copy-limit-field .label')!.textContent).toContain('Max copies at once (optional)');
    expect(el().querySelector('#copy-limit-help')!.textContent).toContain("A team's copy counts once");
    limit.value = '0';
    limit.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    const save = () => [...el().querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent!.trim() === 'Save')!;
    expect(el().textContent).toContain('The copy limit is a whole number from 1 to 500');
    limit.value = '8';
    limit.dispatchEvent(new Event('input'));
    fixture.detectChanges();

    api.updateRoom.and.returnValue(of({ id: 'r1', name: 'Winter Range 2026', surroundTag: 'AMA{x}', updatedAt: null,
      scenario: '## Situation\nA quiet range.', adminScenario: '', environmentMode: 'PER_PLAYER' as const, environmentId: 'lab1',
      teamCredit: 'SEE_TEAMMATES' as const, published: true, maxPlayerCopies: 8 }));
    save().click();
    await fixture.whenStable();
    expect(api.updateRoom).toHaveBeenCalledWith('r1', jasmine.objectContaining({
      environmentMode: 'PER_PLAYER', environmentId: 'lab1', maxPlayerCopies: 8, autoRun: true, pauseStopsAnswers: true,
    }));
  });

  it('shows a lab stored as one copy per team as the owned-copies option, and keeps it', async () => {
    api.room.and.returnValue(of({ id: 'r1', name: 'Winter Range 2026', surroundTag: 'AMA{x}', updatedAt: null,
      scenario: '## Situation\nA quiet range.', adminScenario: '', environmentMode: 'PER_TEAM' as const, environmentId: 'lab1',
      teamCredit: 'SEE_TEAMMATES' as const, published: true, maxPlayerCopies: 4 }));
    TestBed.resetTestingModule();
    TestBed.configureTestingModule({
      imports: [RoomEditorPage],
      providers: [
        provideRouter([]),
        { provide: AuthService, useValue: auth },
        { provide: AuthoringService, useValue: api },
        { provide: RoomsStore, useValue: { load: jasmine.createSpy('load') } },
      ],
    });
    fixture = TestBed.createComponent(RoomEditorPage);
    fixture.componentRef.setInput('roomId', 'r1');
    fixture.detectChanges();
    await fixture.whenStable();
    await new Promise(resolve => setTimeout(resolve));
    fixture.detectChanges();
    goTo('environment');
    const on = modeButtons().filter(b => b.classList.contains('on')).map(b => b.textContent!.trim());
    expect(on).toEqual(['Own copy per team or player']);
    expect(el().querySelector<HTMLInputElement>('.copy-limit')!.value).toBe('4');
    modeButtons().find(b => b.textContent!.trim() === 'Own copy per team or player')!.click();
    fixture.detectChanges();
    expect([...el().querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent!.trim() === 'Save')).toBeUndefined();
  });

  it('sends whether the lab starts and stops itself, and what a pause does', async () => {
    goTo('teams');
    const auto = el().querySelector<HTMLInputElement>('.auto-run input')!;
    expect(auto.checked).toBeTrue();
    expect(el().querySelector('.auto-run')!.textContent).toContain('Start the lab at opens-at and stop it at closes-at');
    const pause = el().querySelector('.pause-stops')!;
    expect(pause.textContent).toContain('When the lab is paused');
    const [machinesOnly, both] = [...pause.querySelectorAll<HTMLInputElement>('input[type=radio]')];
    expect(both.checked).toBeTrue();
    expect(machinesOnly.parentElement!.textContent).toContain('Pause the machines only (questions stay open)');
    machinesOnly.click();
    auto.click();
    fixture.detectChanges();
    api.updateRoom.and.returnValue(of({ id: 'r1', name: 'Winter Range 2026', surroundTag: 'AMA{x}', updatedAt: null,
      scenario: '## Situation\nA quiet range.', adminScenario: '', environmentMode: 'NONE' as const, environmentId: null,
      teamCredit: 'SEE_TEAMMATES' as const, published: true, autoRun: false, pauseStopsAnswers: false }));
    [...el().querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent!.trim() === 'Save')!.click();
    await fixture.whenStable();
    expect(api.updateRoom).toHaveBeenCalledWith('r1', jasmine.objectContaining({ autoRun: false, pauseStopsAnswers: false }));
  });

  const saveLab = async (adminScenario = '') => {
    api.updateRoom.and.returnValue(of({ id: 'r1', name: 'Winter Range 2026', surroundTag: 'AMA{x}', updatedAt: null,
      scenario: '## Situation\nA quiet range.', adminScenario, environmentMode: 'NONE' as const, environmentId: null,
      teamCredit: 'SEE_TEAMMATES' as const, published: true }));
    [...el().querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent!.trim() === 'Save')!.click();
    await fixture.whenStable();
  };

  it('adds categories on the scenario step, suggesting those other labs use, and saves them with the lab', async () => {
    const field = el().querySelector('app-categories-field')!;
    expect(field.querySelector('label')!.textContent!.trim()).toBe('Categories');
    const box = field.querySelector<HTMLInputElement>('input')!;
    box.dispatchEvent(new Event('focus'));
    fixture.detectChanges();
    expect([...field.querySelectorAll('[role="option"]')].map(o => o.textContent!.trim())).toEqual(['Blue team', 'Web']);
    (field.querySelector('[role="option"]') as HTMLElement).click();
    box.value = 'Red team';
    box.dispatchEvent(new Event('input'));
    box.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter' }));
    fixture.detectChanges();
    expect([...field.querySelectorAll('.chips li')].map(li => li.textContent!.trim())).toEqual(['Blue team', 'Red team']);

    await saveLab();
    expect(api.updateRoom).toHaveBeenCalledWith('r1', jasmine.objectContaining({ categories: ['Blue team', 'Red team'] }));
  });

  it('edits the staff-only admin scenario under the scenario', async () => {
    const fields = el().querySelectorAll('app-scenario-field');
    expect(fields.length).toBe(2);
    expect(fields[1].querySelector('.label')!.textContent).toBe('Admin scenario (staff only)');
    expect(fields[1].querySelector('.help')!.textContent).toContain('Only admins, creators and the lab\'s facilitators see this');

    const notes = fields[1].querySelector<HTMLTextAreaElement>('textarea')!;
    notes.value = 'pgAdmin through ssh -L 5050: admin / hunter2 ';
    notes.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    await saveLab();
    expect(api.updateRoom.calls.mostRecent().args[1]).toEqual(jasmine.objectContaining({
      adminScenario: 'pgAdmin through ssh -L 5050: admin / hunter2',
    }));
  });

  it('asks before leaving with unsaved lab settings, and on reload', async () => {
    const confirm = spyOn(TestBed.inject(ConfirmService), 'open').and.returnValue(of('cancel' as const));
    expect(fixture.componentInstance.canLeave()).toBeTrue();
    const name = el().querySelector<HTMLInputElement>('.room-form input')!;
    name.value = 'Winter Range 2027';
    name.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    expect(await fixture.componentInstance.canLeave()).toBeFalse();
    expect(confirm).toHaveBeenCalledWith(jasmine.objectContaining({ title: 'Discard unsaved changes?' }));
    // Karma treats a real beforeunload as a page reload, so call the host listener
    const unload = new Event('beforeunload', { cancelable: true }) as BeforeUnloadEvent;
    (fixture.componentInstance as unknown as { beforeUnload(event: BeforeUnloadEvent): void }).beforeUnload(unload);
    expect(unload.defaultPrevented).toBeTrue();
    confirm.and.returnValue(of('confirm' as const));
    expect(await fixture.componentInstance.canLeave()).toBeTrue();
  });

  it('leaves the admin scenario out of a save that did not touch it', async () => {
    const name = el().querySelector<HTMLInputElement>('.room-form input')!;
    name.value = 'Winter Range 2027';
    name.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    await saveLab();
    expect(api.updateRoom).toHaveBeenCalled();
    expect(Object.keys(api.updateRoom.calls.mostRecent().args[1])).not.toContain('adminScenario');
  });

  it('opened from the lab, goes back to it instead of offering View as player, and after saving', async () => {
    fixture.componentRef.setInput('from', 'lab');
    fixture.detectChanges();
    const links = [...el().querySelectorAll<HTMLAnchorElement>('a.btn')];
    const back = links.find(a => a.textContent!.includes('Back to Winter Range 2026'))!;
    expect(back.getAttribute('href')).toBe('/labs/r1');
    expect(links.some(a => a.textContent!.includes('View as player'))).toBeFalse();

    const router = TestBed.inject(Router);
    const navigate = spyOn(router, 'navigate').and.resolveTo(true);
    const name = el().querySelector<HTMLInputElement>('.room-form input')!;
    name.value = 'Winter Range 2027';
    name.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    api.updateRoom.and.returnValue(of({ id: 'r1', name: 'Winter Range 2027', surroundTag: 'AMA{x}', updatedAt: null,
      scenario: '## Situation\nA quiet range.', adminScenario: '', environmentMode: 'NONE' as const, environmentId: null, teamCredit: 'SEE_TEAMMATES' as const, published: true }));
    [...el().querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent!.trim() === 'Save')!.click();
    await fixture.whenStable();
    expect(navigate).toHaveBeenCalledWith(['/labs', 'r1'], { queryParams: {} });
  });

  it('keeps where it was opened from when moving between steps', async () => {
    fixture.componentRef.setInput('from', 'lab');
    fixture.detectChanges();
    const navigate = spyOn(TestBed.inject(Router), 'navigate').and.resolveTo(true);
    [...el().querySelectorAll<HTMLButtonElement>('.steps .step')].find(b => b.textContent!.includes('Questions'))!.click();
    await fixture.whenStable();
    expect(navigate).toHaveBeenCalledWith([], { queryParams: { step: 'questions' }, queryParamsHandling: 'merge', replaceUrl: true });
  });

  it('treats an empty attempts box as unlimited', () => {
    goTo('questions');
    const input = [...el().querySelectorAll('label.field')]
      .find(field => field.querySelector('.label')!.textContent!.trim() === 'Attempts allowed')!.querySelector('input')!;
    input.value = '';
    input.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    expect(input.placeholder).toBe('Unlimited');
    expect(el().textContent).not.toContain('Allow at least one attempt');
  });

  it('sets the lab clock and answer rate under Teams and scoring and saves them as rules', async () => {
    goTo('teams');
    [...el().querySelectorAll<HTMLButtonElement>('app-lab-rules-fields .seg button')].find(b => b.textContent!.trim() === 'Open for…')!.click();
    fixture.detectChanges();
    const amount = el().querySelector<HTMLInputElement>('[aria-label="How long"]')!;
    amount.value = '90';
    amount.dispatchEvent(new Event('input'));
    const rate = [...el().querySelectorAll('app-lab-rules-fields label.field')]
      .find(f => f.querySelector('.label')?.textContent === 'Answers per minute')!.querySelector<HTMLInputElement>('input')!;
    rate.value = '5';
    rate.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    await saveLab();
    const sent = api.updateRoom.calls.mostRecent().args[1].rules!;
    expect(Date.parse(sent.closesAt!) - Date.parse(sent.opensAt!)).toBe(90 * 60_000);
    expect(sent.answersPerMinute).toBe(5);
    expect(sent.freezeAt).toBeNull();
  });

  it('gives a flag a type, tries an answer against the flags and picks the questions it opens after', async () => {
    goTo('questions');
    const type = el().querySelector<HTMLSelectElement>('[aria-label="Flag type"]')!;
    type.value = 'REGEX';
    type.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    expect(el().textContent).toContain('A regex flag must match the whole answer');

    api.testAnswer.and.returnValue(of({ matches: true, flagIndex: 0 }));
    const answer = el().querySelector<HTMLInputElement>('[aria-label="Answer to test"]')!;
    answer.value = 'f';
    answer.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    [...el().querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent!.trim() === 'Test')!.click();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(api.testAnswer).toHaveBeenCalledWith('r1', [jasmine.objectContaining({ flag: 'f', type: 'REGEX' })], 'f');
    expect(el().querySelector('.test-row [role="status"]')!.textContent).toContain('Accepted');

    const picks = () => [...el().querySelectorAll<HTMLButtonElement>('[aria-labelledby="requires-label"] .pick')];
    expect(picks().map(p => p.textContent!.trim())).toEqual(['Kerberoast', 'Memory Lane']);
    // Memory Lane already waits on this question, so picking it would make a loop
    expect(picks()[1].disabled).toBeTrue();
    picks()[0].click();
    fixture.detectChanges();
    expect(picks()[0].getAttribute('aria-pressed')).toBe('true');

    api.update.and.callFake(saved => of(saved));
    [...el().querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent!.trim() === 'Save' && b.closest('.editor-card'))!.click();
    await fixture.whenStable();
    expect(api.update).toHaveBeenCalledWith(jasmine.objectContaining({
      requires: ['Kerberoast'], flags: [jasmine.objectContaining({ type: 'REGEX' })],
    }));
  });
});

describe('RoomEditorPage steps', () => {
  let fixture: ComponentFixture<RoomEditorPage>;
  let api: jasmine.SpyObj<AuthoringService>;
  const el = () => fixture.nativeElement as HTMLElement;

  beforeEach(async () => {
    const auth = new FakeAuthService();
    auth.signIn({ id: 'c1', username: 'aokafor' }, 'CREATOR');
    api = jasmine.createSpyObj<AuthoringService>('AuthoringService', [
      'room', 'adminScenario', 'challenges', 'players', 'facilitators', 'facilitatorCandidates', 'labs', 'categories', 'files', 'createRoom', 'updateRoom',
    ]);
    api.labs.and.returnValue(of([{ id: 'lab1', name: 'Hunt', published: true }]));
    api.createRoom.and.returnValue(of({ id: 'r9', name: 'Night Shift', surroundTag: 'CTF{x}', updatedAt: null, scenario: 'x', adminScenario: '',
      environmentMode: 'NONE' as const, environmentId: null,
      teamCredit: 'SEE_TEAMMATES' as const, published: false }));
    TestBed.configureTestingModule({
      imports: [RoomEditorPage],
      providers: [
        provideRouter([]),
        { provide: AuthService, useValue: auth },
        { provide: AuthoringService, useValue: api },
        { provide: RoomsStore, useValue: { load: jasmine.createSpy('load') } },
      ],
    });
    fixture = TestBed.createComponent(RoomEditorPage);
    fixture.componentRef.setInput('roomId', 'new');
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
  });

  it('starts a new lab on the scenario step from the template and saves it as a draft', async () => {
    expect(el().querySelector('h1')!.textContent).toContain('New lab');
    const steps = [...el().querySelectorAll<HTMLButtonElement>('.steps .step')];
    expect(steps.map(s => s.textContent!.replace(/\d/, '').trim())).toEqual(['Scenario', 'Environment', 'Questions', 'Teams and scoring', 'Try it', 'Preview and publish']);
    expect(steps.slice(1).every(s => s.disabled)).toBeTrue();
    const textarea = el().querySelector<HTMLTextAreaElement>('textarea')!;
    expect(textarea.value).toContain('## Situation');
    expect(textarea.value).toContain('## Getting in');
    expect(el().querySelector('.scenario-preview h3')!.textContent).toBe('Situation');

    const name = el().querySelector<HTMLInputElement>('.room-form input')!;
    name.value = 'Night Shift';
    name.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    const router = TestBed.inject(Router);
    spyOn(router, 'navigate').and.resolveTo(true);
    [...el().querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent!.trim() === 'Create draft and continue')!.click();
    await fixture.whenStable();
    expect(api.createRoom).toHaveBeenCalledWith(jasmine.objectContaining({ name: 'Night Shift', published: false }));
    expect(router.navigate).toHaveBeenCalledWith(['/build/labs', 'r9'], { queryParams: { step: 'environment' }, replaceUrl: true });
  });
});
