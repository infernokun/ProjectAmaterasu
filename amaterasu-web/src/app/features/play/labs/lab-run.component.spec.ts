import { ComponentFixture, TestBed } from '@angular/core/testing';
import { Subject, of } from 'rxjs';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { PlayApiService } from '../data/play-api.service';
import { EnvironmentActionResult, EnvironmentView, LabRunView, SecurityOnionStatus } from '../data/play.models';
import { LabRunBusy, serverBusy } from './manage/lab-run-busy';
import { LabRunComponent, datasetRecords } from './lab-run.component';

describe('LabRunComponent', () => {
  let fixture: ComponentFixture<LabRunComponent>;
  let api: jasmine.SpyObj<PlayApiService>;
  let confirm: jasmine.SpyObj<ConfirmService>;

  const future = (hours: number) => new Date(Date.now() + hours * 3_600_000).toISOString();
  const run = (patch: Partial<LabRunView> = {}): LabRunView => ({
    state: 'STOPPED', changedAt: null, changedBy: null, autoRun: true, opensAt: null, closesAt: null, pauseStopsAnswers: true,
    session: null,
    ...patch,
  });
  const view = (patch: Partial<LabRunView> = {}): EnvironmentView => ({
    labId: 'def1', labName: 'Hunt', labType: 'VIRTUAL_MACHINE', mode: 'PER_PLAYER', status: 'NOT_RUNNING', trackerId: null, tracker: null,
    canControl: true, note: null, copiesRunning: 0, copies: [], ownedCopies: true, labState: patch.state ?? 'STOPPED', labRun: run(patch),
  });
  const done = { successful: true, message: 'Done', environment: null };

  function render(environment: EnvironmentView) {
    api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['startLab', 'pauseLab', 'stopLab']);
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
    expect(buttons()).toEqual(['Start lab']);
    expect(el().querySelector('.session-line')).toBeNull();
    const started = view({ state: 'RUNNING' });
    api.startLab.and.returnValue(of({ successful: true, message: 'Lab started', environment: started }));
    const emitted: EnvironmentView[] = [];
    fixture.componentInstance.changed.subscribe(env => emitted.push(env));
    await click('Start lab');
    expect(api.startLab).toHaveBeenCalledWith('lab1');
    expect(emitted).toEqual([started]);
  });

  it('says who started a running lab and pauses it', async () => {
    render(view({ state: 'RUNNING', changedAt: '2026-12-09T09:00:00Z', changedBy: 'dkim' }));
    expect(text(el().querySelector('.state'))).toBe('Running');
    expect(text(el().querySelector('.when'))).toContain('Started');
    expect(text(el().querySelector('.when'))).toContain('by dkim');
    expect(buttons()).toEqual(['Pause lab', 'Stop lab']);
    api.pauseLab.and.returnValue(of(done));
    await click('Pause lab');
    expect(api.pauseLab).toHaveBeenCalledWith('lab1');
  });

  it('resumes a paused lab', async () => {
    render(view({ state: 'PAUSED' }));
    expect(text(el().querySelector('.state'))).toBe('Paused');
    expect(buttons()).toEqual(['Resume lab', 'Stop lab']);
    api.startLab.and.returnValue(of(done));
    await click('Resume lab');
    expect(api.startLab).toHaveBeenCalledWith('lab1');
  });

  it('asks before stopping the lab, and can pause instead', async () => {
    render(view({ state: 'RUNNING' }));
    confirm.open.and.returnValue(of('confirm'));
    api.stopLab.and.returnValue(of(done));
    await click('Stop lab');
    const asked = confirm.open.calls.mostRecent().args[0];
    expect(asked.message).toContain('waiting line is emptied');
    expect(asked.message).toContain('session ends');
    expect(asked.typeToConfirm).toBe('Hunt');
    expect(api.stopLab).toHaveBeenCalledWith('lab1');

    confirm.open.and.returnValue(of('alternative'));
    api.pauseLab.and.returnValue(of(done));
    await click('Stop lab');
    expect(api.pauseLab).toHaveBeenCalledWith('lab1');
    expect(api.stopLab).toHaveBeenCalledTimes(1);
  });

  it("names the lab itself in the Stop confirm when it is given", async () => {
    render(view({ state: 'RUNNING' }));
    fixture.componentRef.setInput('roomName', 'CPT185 Day 1');
    fixture.detectChanges();
    confirm.open.and.returnValue(of('cancel'));
    await click('Stop lab');
    expect(confirm.open.calls.mostRecent().args[0]).toEqual(jasmine.objectContaining({ title: 'Stop CPT185 Day 1?', typeToConfirm: 'CPT185 Day 1' }));
  });

  it('holds every run button back while a lab-wide action runs in another view of the lab', () => {
    render(view({ state: 'RUNNING' }));
    const busy = TestBed.inject(LabRunBusy);
    busy.begin('lab1', 'stop');
    fixture.detectChanges();
    expect(text(el().querySelector('.state'))).toBe('Stopping…');
    expect(el().querySelector('.busy-line')).not.toBeNull();
    expect([...el().querySelectorAll<HTMLButtonElement>('.run-actions button')].every(b => b.disabled)).toBeTrue();
    busy.end('lab1', 'stop');
    fixture.detectChanges();
    expect(text(el().querySelector('.state'))).toBe('Running');
    expect([...el().querySelectorAll<HTMLButtonElement>('.run-actions button')].some(b => b.disabled)).toBeFalse();
  });

  it('keeps Start off while the server is still stopping the copies', () => {
    render(view({ state: 'STOPPED', busy: 'STOPPING' }));
    expect(text(el().querySelector('.state'))).toBe('Stopping…');
    expect(button('Start lab').disabled).toBeTrue();
  });

  it('shows a stop that goes on in the background as stopping until the server clears it', async () => {
    render(view({ state: 'RUNNING' }));
    const toast = TestBed.inject(ToastService) as jasmine.SpyObj<ToastService>;
    fixture.componentInstance.changed.subscribe(environment => fixture.componentRef.setInput('environment', environment));
    const message = 'Hunt stopped. 4 copies are stopping in the background.';
    api.stopLab.and.returnValue(of({ successful: true, message, environment: view({ state: 'STOPPED', busy: 'STOPPING', job: 'STOPPING' }) }));
    confirm.open.and.returnValue(of('confirm'));
    await click('Stop lab');
    expect(toast.success).toHaveBeenCalledWith(message);
    expect(TestBed.inject(LabRunBusy).of('lab1')).toBeNull();
    expect(text(el().querySelector('.state'))).toBe('Stopping…');
    expect(text(el().querySelector('.busy-line'))).toContain('Stopping and removing every copy');
    expect(button('Start lab').disabled).toBeTrue();

    fixture.componentRef.setInput('environment', view({ state: 'STOPPED' }));
    fixture.detectChanges();
    expect(text(el().querySelector('.state'))).toBe('Not started');
    expect(el().querySelector('.busy-line')).toBeNull();
    expect(button('Start lab').disabled).toBeFalse();
  });

  it('shows a pause in the background the same way, and a resume as resuming', () => {
    render(view({ state: 'PAUSED', busy: 'PAUSING' }));
    expect(text(el().querySelector('.state'))).toBe('Pausing…');
    expect(button('Resume lab').disabled).toBeTrue();
    expect(button('Stop lab').disabled).toBeTrue();
    TestBed.resetTestingModule();
    render(view({ state: 'RUNNING', busy: 'RESUMING' }));
    expect(text(el().querySelector('.state'))).toBe('Resuming…');
  });

  it('holds the buttons back for the whole request when the stop is slow', async () => {
    render(view({ state: 'RUNNING' }));
    const reply = new Subject<EnvironmentActionResult>();
    api.stopLab.and.returnValue(reply);
    confirm.open.and.returnValue(of('confirm'));
    button('Stop lab').click();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(TestBed.inject(LabRunBusy).of('lab1')).toBe('stop');
    expect(button('Pause lab').disabled).toBeTrue();
    reply.next({ successful: true, message: 'Stopped', environment: null });
    reply.complete();
    await fixture.whenStable();
    expect(TestBed.inject(LabRunBusy).of('lab1')).toBeNull();
  });

  it('does not stop when the dialog is cancelled', async () => {
    render(view({ state: 'RUNNING' }));
    confirm.open.and.returnValue(of('cancel'));
    await click('Stop lab');
    expect(api.stopLab).not.toHaveBeenCalled();
  });

  it('shows the open session and how many joined it', () => {
    render(view({ state: 'RUNNING', session: { id: 's1', number: 3, startedAt: null, startedBy: 'dkim', players: 12 } }));
    expect(text(el().querySelector('.session-line'))).toBe('Session 3 · 12 players joined');
  });

  it('says what a pause does to the questions', () => {
    render(view({ state: 'RUNNING' }));
    expect(text(el().querySelector('.pause-line'))).toBe('Questions close while paused');
    TestBed.resetTestingModule();
    render(view({ state: 'RUNNING', pauseStopsAnswers: false }));
    expect(text(el().querySelector('.pause-line'))).toBe('Questions stay open while paused');
  });

  it('shows when the lab starts and stops itself', () => {
    const opensAt = future(2);
    render(view({ opensAt, closesAt: future(4) }));
    const lines = [...el().querySelectorAll('.schedule')].map(line => text(line));
    expect(lines[0]).toContain('Starts itself at');
    expect(lines[1]).toContain('Stops itself at');
    expect(el().querySelector('.picker-toggle')).toBeNull();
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

  it('reads the lab-wide action the server says is running', () => {
    const base = run();
    expect(serverBusy(base)).toBeNull();
    expect(serverBusy(null)).toBeNull();
    expect(serverBusy({ ...base, busy: 'STOPPING' } as LabRunView)).toBe('stop');
    expect(serverBusy({ ...base, busy: 'pause' } as LabRunView)).toBe('pause');
    expect(serverBusy({ ...base, busy: 'RESUMING' } as LabRunView)).toBe('start');
    expect(serverBusy({ ...base, job: 'PAUSING' })).toBe('pause');
    expect(serverBusy({ ...base, busy: null } as LabRunView)).toBeNull();
  });
});
