import { ComponentFixture, TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { ToastService } from '../../../../shared/services/toast.service';
import { LabManageApi } from './lab-manage-api.service';
import { LabControls } from './lab-manage.models';
import { ManageActions } from './manage-actions.service';
import { ManageControlsComponent } from './manage-controls.component';

describe('ManageControlsComponent', () => {
  let fixture: ComponentFixture<ManageControlsComponent>;
  let api: jasmine.SpyObj<LabManageApi>;
  let actions: ManageActions;
  const controls = (patch: Partial<LabControls> = {}, freezeAt: string | null = null): LabControls => ({
    rules: { opensAt: null, closesAt: null, freezeAt, answersPerMinute: 10 }, answersClosed: false, labState: 'RUNNING',
    pauseStopsAnswers: true, ...patch,
  });
  const el = () => fixture.nativeElement as HTMLElement;
  const button = (label: string) => [...el().querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent!.trim() === label)!;

  beforeEach(async () => {
    api = jasmine.createSpyObj<LabManageApi>('LabManageApi', ['controls', 'freeze']);
    api.controls.and.returnValue(of(controls()));
    TestBed.configureTestingModule({
      imports: [ManageControlsComponent],
      providers: [
        ManageActions,
        { provide: LabManageApi, useValue: api },
        { provide: ToastService, useValue: jasmine.createSpyObj('ToastService', ['success', 'error']) },
      ],
    });
    actions = TestBed.inject(ManageActions);
    actions.labId.set('r1');
    fixture = TestBed.createComponent(ManageControlsComponent);
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
  });

  it('shows open answers, a live scoreboard and the answer rate, with no pause switch of its own', () => {
    expect(el().querySelector('.answers')!.textContent).toContain('Open');
    expect(button('Pause')).toBeUndefined();
    expect(el().textContent).toContain('Live');
    expect(el().textContent).toContain('10 answers a minute');
  });

  it('says answers are closed while the lab is paused or not started, and has no answers line without a run', async () => {
    const render = async (value: LabControls) => {
      api.controls.and.returnValue(of(value));
      actions.changed();
      fixture.detectChanges();
      await fixture.whenStable();
      fixture.detectChanges();
    };
    await render(controls({ answersClosed: true, labState: 'PAUSED' }));
    expect(el().querySelector('.answers')!.textContent).toContain('Closed while paused');
    await render(controls({ answersClosed: true, labState: 'STOPPED' }));
    expect(el().querySelector('.answers')!.textContent).toContain('Closed until the lab starts');
    await render(controls({ labState: null }));
    expect(el().querySelector('.answers')).toBeNull();
  });

  it('freezes the scoreboard now and unfreezes it', async () => {
    const frozenAt = new Date(Date.now() - 1000).toISOString();
    api.freeze.and.returnValue(of({ data: controls({}, frozenAt), message: 'Scoreboard freeze set' }));
    button('Freeze now').click();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(api.freeze).toHaveBeenCalledWith('r1', jasmine.any(String));
    expect(el().textContent).toContain('Frozen at');

    api.freeze.and.returnValue(of({ data: controls(), message: 'Scoreboard unfrozen' }));
    button('Unfreeze').click();
    await fixture.whenStable();
    expect(api.freeze).toHaveBeenCalledWith('r1', null);
  });
});
