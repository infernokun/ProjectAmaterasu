import { ComponentFixture, TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { LabStatus } from '../../../enums/lab-status.enum';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { ToastService } from '../../../shared/services/toast.service';
import { PlayApiService } from '../data/play-api.service';
import { RoomPlayStore } from '../rooms/room-play.store';
import { CopyLifetimeComponent } from './copy-lifetime.component';

describe('CopyLifetimeComponent', () => {
  let fixture: ComponentFixture<CopyLifetimeComponent>;
  let api: jasmine.SpyObj<PlayApiService>;
  const MIN = 60_000;

  const tracker = (left: number, patch: object = {}) => new LabTracker({
    id: 't1', labStatus: LabStatus.ACTIVE, extensionsUsed: 0, expiresAt: new Date(Date.now() + left).toISOString(),
    lastActivityAt: new Date().toISOString(),
    labStarted: { id: 'def1', name: 'Hunt', copyLifetimeMinutes: 60, extendMinutes: 15, maxExtensions: 1 },
    ...patch,
  });

  function render(copy: LabTracker | null, allowExtend = true, offset?: number) {
    api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['extendCopy']);
    TestBed.configureTestingModule({
      imports: [CopyLifetimeComponent],
      providers: [
        { provide: PlayApiService, useValue: api },
        { provide: ToastService, useValue: jasmine.createSpyObj('ToastService', ['success', 'error', 'show']) },
        ...(offset !== undefined ? [{ provide: RoomPlayStore, useValue: { clockOffset: () => offset } }] : []),
      ],
    });
    fixture = TestBed.createComponent(CopyLifetimeComponent);
    fixture.componentRef.setInput('tracker', copy);
    fixture.componentRef.setInput('allowExtend', allowExtend);
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const extendButton = () => el().querySelector<HTMLButtonElement>('.extend');

  it("counts down by the server's clock inside a lab", () => {
    render(tracker(42 * MIN + 30_000), true, 30 * MIN);
    expect(el().querySelector('.lifetime')!.textContent!.trim()).toBe('Pauses in 13 m');
  });

  it('shows the time left without Extend while there is plenty', () => {
    render(tracker(42 * MIN + 30_000));
    expect(el().querySelector('.lifetime')!.textContent!.trim()).toBe('Pauses in 43 m');
    expect(el().querySelector('.lifetime')!.classList).toContain('s-off');
    expect(extendButton()).toBeNull();
  });

  it('offers Extend in the last fifteen minutes and applies the new deadline', async () => {
    render(tracker(10 * MIN));
    expect(el().querySelector('.lifetime')!.classList).toContain('s-warn');
    expect(extendButton()!.textContent).toContain('Extend 15 m');
    expect(extendButton()!.title).toBe('Adds 15 m. This is the last extend.');
    const raw = { ...tracker(25 * MIN), extensionsUsed: 1 };
    api.extendCopy.and.returnValue(of(raw));
    const emitted: LabTracker[] = [];
    fixture.componentInstance.extended.subscribe(copy => emitted.push(copy));

    extendButton()!.click();
    await fixture.whenStable();

    expect(api.extendCopy).toHaveBeenCalledWith('t1');
    expect(emitted[0].extensionsUsed).toBe(1);
  });

  it('has no Extend for viewers who may not, or when none are left', () => {
    render(tracker(10 * MIN), false);
    expect(extendButton()).toBeNull();
    TestBed.resetTestingModule();
    render(tracker(10 * MIN, { extensionsUsed: 1 }));
    expect(extendButton()).toBeNull();
  });

  it('describes an idle limit and shows nothing for a copy that is not running', () => {
    render(tracker(0, { expiresAt: null, labStarted: { name: 'Hunt', idlePauseMinutes: 30 } }));
    expect(el().textContent).toContain('Pauses after 30 m idle');
    TestBed.resetTestingModule();
    render(tracker(10 * MIN, { labStatus: LabStatus.PAUSED }));
    expect(el().textContent!.trim()).toBe('');
  });
});
