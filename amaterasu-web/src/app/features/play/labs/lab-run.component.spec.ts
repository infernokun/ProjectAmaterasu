import { ComponentFixture, TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { PlayApiService } from '../data/play-api.service';
import { EnvironmentView, LabRunView, SecurityOnionStatus } from '../data/play.models';
import { LabRunComponent, datasetRecords, prepareLine } from './lab-run.component';

describe('LabRunComponent', () => {
  let fixture: ComponentFixture<LabRunComponent>;
  let api: jasmine.SpyObj<PlayApiService>;
  let confirm: jasmine.SpyObj<ConfirmService>;

  const future = (hours: number) => new Date(Date.now() + hours * 3_600_000).toISOString();
  const run = (patch: Partial<LabRunView> = {}): LabRunView => ({
    state: 'STOPPED', changedAt: null, changedBy: null, autoRun: true, opensAt: null, closesAt: null, prepareLeadMinutes: 10,
    roster: null, prepare: null,
    choices: {
      teams: [{ id: 'red', name: 'Red', members: 3 }, { id: 'blue', name: 'Blue', members: 2 }],
      players: [{ id: 'u1', username: 'ana', teamId: 'red' }, { id: 'u2', username: 'bo', teamId: null }],
    },
    ...patch,
  });
  const view = (patch: Partial<LabRunView> = {}): EnvironmentView => ({
    labId: 'def1', labName: 'Hunt', labType: 'VIRTUAL_MACHINE', mode: 'PER_PLAYER', status: 'NOT_RUNNING', trackerId: null, tracker: null,
    canControl: true, note: null, copiesRunning: 0, copies: [], ownedCopies: true, labState: patch.state ?? 'STOPPED', labRun: run(patch),
  });
  const done = { successful: true, message: 'Done', environment: null };

  function render(environment: EnvironmentView) {
    api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['startLab', 'pauseLab', 'stopLab', 'prepareCopies', 'saveRoster']);
    confirm = jasmine.createSpyObj<ConfirmService>('ConfirmService', ['open']);
    TestBed.configureTestingModule({
      imports: [LabRunComponent],
      providers: [
        { provide: PlayApiService, useValue: api },
        { provide: ConfirmService, useValue: confirm },
        { provide: ToastService, useValue: jasmine.createSpyObj('ToastService', ['success', 'show', 'error']) },
      ],
    });
    fixture = TestBed.createComponent(LabRunComponent);
    fixture.componentRef.setInput('labId', 'lab1');
    fixture.componentRef.setInput('environment', environment);
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const text = (node: Element | null) => node!.textContent!.replace(/\s+/g, ' ').trim();
  const button = (label: string) => [...el().querySelectorAll<HTMLButtonElement>('button')].find(b => text(b) === label)!;
  const buttons = () => [...el().querySelectorAll<HTMLButtonElement>('.run-actions button')].map(b => text(b));
  const click = async (label: string) => {
    button(label).click();
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
  };

  it('starts a stopped lab and passes on the new environment', async () => {
    render(view());
    expect(text(el().querySelector('.state'))).toBe('Not started');
    expect(buttons()).toEqual(['Start lab', 'Prepare copies for…']);
    const started = view({ state: 'RUNNING' });
    api.startLab.and.returnValue(of({ successful: true, message: 'Lab started', environment: started }));
    const emitted: EnvironmentView[] = [];
    fixture.componentInstance.changed.subscribe(env => emitted.push(env));
    await click('Start lab');
    expect(api.startLab).toHaveBeenCalledWith('lab1', undefined);
    expect(emitted).toEqual([started]);
  });

  it('says who started a running lab and pauses it', async () => {
    render(view({ state: 'RUNNING', changedAt: '2026-12-09T09:00:00Z', changedBy: 'dkim' }));
    expect(text(el().querySelector('.state'))).toBe('Running');
    expect(text(el().querySelector('.when'))).toContain('Started');
    expect(text(el().querySelector('.when'))).toContain('by dkim');
    expect(buttons()).toEqual(['Pause lab', 'Stop lab', 'Prepare copies for…']);
    api.pauseLab.and.returnValue(of(done));
    await click('Pause lab');
    expect(api.pauseLab).toHaveBeenCalledWith('lab1');
  });

  it('resumes a paused lab', async () => {
    render(view({ state: 'PAUSED' }));
    expect(text(el().querySelector('.state'))).toBe('Paused');
    expect(buttons()).toEqual(['Resume lab', 'Stop lab', 'Prepare copies for…']);
    api.startLab.and.returnValue(of(done));
    await click('Resume lab');
    expect(api.startLab).toHaveBeenCalledWith('lab1', undefined);
  });

  it('asks before stopping the lab, and can pause instead', async () => {
    render(view({ state: 'RUNNING' }));
    confirm.open.and.returnValue(of('confirm'));
    api.stopLab.and.returnValue(of(done));
    await click('Stop lab');
    const asked = confirm.open.calls.mostRecent().args[0];
    expect(asked.message).toContain('waiting line is emptied');
    expect(asked.typeToConfirm).toBe('Hunt');
    expect(api.stopLab).toHaveBeenCalledWith('lab1');

    confirm.open.and.returnValue(of('alternative'));
    api.pauseLab.and.returnValue(of(done));
    await click('Stop lab');
    expect(api.pauseLab).toHaveBeenCalledWith('lab1');
    expect(api.stopLab).toHaveBeenCalledTimes(1);
  });

  it('does not stop when the dialog is cancelled', async () => {
    render(view({ state: 'RUNNING' }));
    confirm.open.and.returnValue(of('cancel'));
    await click('Stop lab');
    expect(api.stopLab).not.toHaveBeenCalled();
  });

  it('prepares copies for everyone by default', async () => {
    render(view({ state: 'RUNNING' }));
    await click('Prepare copies for…');
    api.prepareCopies.and.returnValue(of(done));
    await click('Prepare');
    expect(api.prepareCopies).toHaveBeenCalledWith('lab1', { everyone: true, teamIds: [], playerIds: [], save: false });
    expect(el().querySelector('.picker')).toBeNull();
  });

  it('prepares chosen teams and players and saves them as the roster', async () => {
    render(view({ state: 'RUNNING' }));
    await click('Prepare copies for…');
    const chosen = el().querySelectorAll<HTMLInputElement>('.picker input[type=radio]')[1];
    chosen.click();
    fixture.detectChanges();
    expect(button('Prepare').disabled).toBeTrue();
    el().querySelector<HTMLInputElement>('[data-team="blue"]')!.click();
    el().querySelector<HTMLInputElement>('[data-player="u2"]')!.click();
    el().querySelector<HTMLInputElement>('.save-roster')!.click();
    fixture.detectChanges();
    api.prepareCopies.and.returnValue(of(done));
    await click('Prepare');
    expect(api.prepareCopies).toHaveBeenCalledWith('lab1', { everyone: false, teamIds: ['blue'], playerIds: ['u2'], save: true });
  });

  it('starts a stopped lab with a roster from the picker', async () => {
    render(view());
    await click('Prepare copies for…');
    el().querySelectorAll<HTMLInputElement>('.picker input[type=radio]')[1].click();
    fixture.detectChanges();
    el().querySelector<HTMLInputElement>('[data-team="red"]')!.click();
    fixture.detectChanges();
    api.startLab.and.returnValue(of(done));
    await click('Start lab and prepare');
    expect(api.startLab).toHaveBeenCalledWith('lab1', { everyone: false, teamIds: ['red'], playerIds: [], save: false });
  });

  it('shows the saved roster by name, opens the picker on it, and clears it', async () => {
    render(view({ roster: { everyone: false, teamIds: ['red'], playerIds: ['u2'] } }));
    expect(text(el().querySelector('.roster'))).toContain('Saved roster: Red, bo');
    await click('Prepare copies for…');
    expect(el().querySelector<HTMLInputElement>('[data-team="red"]')!.checked).toBeTrue();
    expect(el().querySelector<HTMLInputElement>('[data-player="u2"]')!.checked).toBeTrue();
    api.saveRoster.and.returnValue(of(done));
    await click('Clear');
    expect(api.saveRoster).toHaveBeenCalledWith('lab1', { everyone: false, teamIds: [], playerIds: [] });
  });

  it('shows how preparing goes, with the failures', () => {
    render(view({ state: 'RUNNING', prepare: { total: 12, ready: 5, starting: 2, waiting: 3, failed: 1, done: false, cancelled: false,
      startedAt: '2026-12-09T09:00:00Z', by: 'dkim', failures: ['Blue: no server has room'] } }));
    expect(text(el().querySelector('.prep-line'))).toBe('Preparing 12 copies: 5 ready, 2 starting, 3 in line, 1 failed');
    expect(el().querySelector<HTMLElement>('.progress .bar span')!.style.width).toBe('50%');
    expect(text(el().querySelector('.failures'))).toContain('Blue: no server has room');
  });

  it('says when preparing finished', () => {
    expect(prepareLine({ total: 3, ready: 3, starting: 0, waiting: 0, failed: 0, done: true, cancelled: false, startedAt: '', by: null,
      failures: [] })).toBe('Prepared 3 copies: 3 ready');
  });

  it('shows when the lab starts and stops itself', () => {
    const opensAt = future(2);
    render(view({ opensAt, closesAt: future(4), roster: { everyone: true, teamIds: [], playerIds: [] }, prepareLeadMinutes: 15 }));
    const lines = [...el().querySelectorAll('.schedule')].map(line => text(line));
    expect(lines[0]).toContain('Starts itself at');
    expect(lines[0]).toContain('prepares the roster 15 min before');
    expect(lines[1]).toContain('Stops itself at');
    expect(text(el().querySelector('.roster'))).toContain('everyone who can see the lab');
  });

  it('leaves the schedule out when the lab does not run itself', () => {
    render(view({ autoRun: false, opensAt: future(2), closesAt: future(4) }));
    expect(el().querySelector('.schedule')).toBeNull();
  });

  describe('Security Onion dataset', () => {
    const so = (patch: Partial<SecurityOnionStatus> = {}): SecurityOnionStatus => ({
      dataset: 'netwatch-dead-air', server: 'so-main', state: 'loaded', records: 16503, expectedRecords: 16503,
      message: 'Loaded (loaded in 66s)', checkedAt: '2026-12-09T09:00:00Z', ...patch,
    });

    const show = (environment: EnvironmentView) => {
      fixture.componentRef.setInput('environment', environment);
      fixture.detectChanges();
    };

    it('is left out when the environment has none', () => {
      render(view({ securityOnion: null }));
      expect(el().querySelector('.so')).toBeNull();
      show(view());
      expect(el().querySelector('.so')).toBeNull();
    });

    it('shows the dataset, its state, records and the message', () => {
      render(view({ state: 'RUNNING', securityOnion: so() }));
      expect(text(el().querySelector('.so-head'))).toContain('Security Onion · netwatch-dead-air');
      const chip = el().querySelector('.so-state')!;
      expect(text(chip)).toBe('Loaded');
      expect(chip.classList).toContain('s-active');
      expect(text(el().querySelector('.so-records'))).toBe('16,503 records');
      expect(text(el().querySelector('.so-message'))).toBe('Loaded (loaded in 66s).');
      expect(text(el().querySelector('.state'))).toBe('Running');
    });

    it('spins while loading and marks what needs attention', () => {
      render(view({ state: 'RUNNING', securityOnion: so({ state: 'loading', records: 8734, message: 'Loading; Security Onion takes a minute or two' }) }));
      const chip = () => el().querySelector('.so-state')!;
      expect(chip().classList).toContain('s-work');
      expect(chip().querySelector('app-icon')).not.toBeNull();
      expect(text(el().querySelector('.so-records'))).toBe('8,734 of 16,503 records');

      show(view({ state: 'RUNNING', securityOnion: so({ state: 'missing', records: null, expectedRecords: null,
        message: 'Not on the node: upload it (lab push-dataset) before starting the lab' }) }));
      expect(text(chip())).toBe('Not uploaded');
      expect(chip().classList).toContain('s-bad');
      expect(el().querySelector('.so-records')).toBeNull();

      show(view({ securityOnion: so({ state: 'not_loaded', records: null, message: null }) }));
      expect(chip().classList).toContain('s-warn');
      expect(el().querySelector('.so-message')).toBeNull();
    });

    it('counts records', () => {
      expect(datasetRecords(so({ records: 1, expectedRecords: null }))).toBe('1 record');
      expect(datasetRecords(so({ state: 'unloading', records: 200, expectedRecords: 16503 }))).toBe('200 records');
      expect(datasetRecords(so({ records: null }))).toBe('');
    });
  });
});
