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
    rules: { opensAt: null, closesAt: null, freezeAt, answersPerMinute: 10 }, submissionsPaused: false, ...patch,
  });
  const el = () => fixture.nativeElement as HTMLElement;
  const button = (label: string) => [...el().querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent!.trim() === label)!;

  beforeEach(async () => {
    api = jasmine.createSpyObj<LabManageApi>('LabManageApi', ['controls', 'pause', 'freeze']);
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

  it('shows open submissions, a live scoreboard and the answer rate', () => {
    expect(el().textContent).toContain('Open');
    expect(el().textContent).toContain('Live');
    expect(el().textContent).toContain('10 answers a minute');
  });

  it('pauses submissions and tells every tab', async () => {
    api.pause.and.returnValue(of({ data: controls({ submissionsPaused: true }), message: 'Submissions paused' }));
    const before = actions.version();
    button('Pause').click();
    await fixture.whenStable();
    fixture.detectChanges();
    expect(api.pause).toHaveBeenCalledWith('r1', true);
    expect(el().querySelector('.chip')!.textContent).toContain('Paused');
    expect(button('Resume')).toBeDefined();
    expect(actions.version()).toBeGreaterThan(before);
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
