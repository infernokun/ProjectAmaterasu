import { ComponentFixture, TestBed } from '@angular/core/testing';
import { MatDialog } from '@angular/material/dialog';
import { of } from 'rxjs';
import { ToastService } from '../../../../shared/services/toast.service';
import { CopyRebuild } from '../copy-rebuild';
import { LabManageApi } from './lab-manage-api.service';
import { LabSession } from './lab-manage.models';
import { ManageActions } from './manage-actions.service';
import { ManageSessionsComponent, byWhom, span } from './manage-sessions.component';

describe('ManageSessionsComponent', () => {
  let fixture: ComponentFixture<ManageSessionsComponent>;
  let api: jasmine.SpyObj<LabManageApi>;
  let actions: ManageActions;

  const session = (patch: Partial<LabSession> = {}): LabSession => ({
    id: 's1', number: 1, startedAt: '2026-12-09T09:00:00Z', startedBy: 'dkim', endedAt: '2026-12-09T11:05:00Z', endedBy: 'system',
    endReason: 'SCHEDULE', durationSeconds: 7500, pausedSeconds: 600, pauses: 1, paused: false,
    players: [{ userId: 'u1', username: 'ana', teamId: 't1', teamName: 'Red', joinedAt: '2026-12-09T09:02:00Z', points: 250, solved: 3 }],
    ...patch,
  });

  async function render(list: LabSession[]) {
    api = jasmine.createSpyObj<LabManageApi>('LabManageApi', ['sessions', 'resetAll']);
    api.sessions.and.returnValue(of(list));
    TestBed.configureTestingModule({
      imports: [ManageSessionsComponent],
      providers: [
        ManageActions,
        { provide: LabManageApi, useValue: api },
        { provide: MatDialog, useValue: jasmine.createSpyObj('MatDialog', ['open']) },
        { provide: CopyRebuild, useValue: {} },
        { provide: ToastService, useValue: jasmine.createSpyObj('ToastService', ['success', 'show', 'error']) },
      ],
    });
    actions = TestBed.inject(ManageActions);
    actions.labId.set('r1');
    fixture = TestBed.createComponent(ManageSessionsComponent);
    fixture.detectChanges();
    await fixture.whenStable();
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const text = (node: Element | null) => node!.textContent!.replace(/\s+/g, ' ').trim();

  it('lists sessions newest first with who started and stopped them and each player at the end', async () => {
    await render([session({ id: 's2', number: 2, endedAt: null, endedBy: null, endReason: null, startedBy: 'dkim', players: [] }), session()]);
    expect(api.sessions).toHaveBeenCalledWith('r1');
    const rows = el().querySelectorAll('.session');
    expect(rows.length).toBe(2);
    expect(text(rows[0].querySelector('summary'))).toContain('Session 2');
    expect(text(rows[0].querySelector('summary'))).toContain('Running');
    expect(text(rows[0])).toContain('Nobody joined yet.');
    const ended = text(rows[1].querySelector('summary'));
    expect(ended).toContain('2 h 5 m (10 m paused)');
    expect(ended).toContain('Started by dkim; stopped by the schedule');
    expect(ended).toContain('1 player');
    const row = text(rows[1].querySelector('tbody tr'));
    expect(row).toContain('ana');
    expect(row).toContain('Red');
    expect(row).toContain('250');
    expect(row).toContain('3');
  });

  it('says when there are none, and offers resetting all progress', async () => {
    await render([]);
    expect(el().textContent).toContain('No sessions yet');
    const resetAll = spyOn(actions, 'resetAll').and.resolveTo();
    expect(el().querySelector<HTMLButtonElement>('.reset-all')!.disabled).withContext('no lab name yet').toBeTrue();
    actions.roomName.set('Pivot');
    fixture.detectChanges();
    el().querySelector<HTMLButtonElement>('.reset-all')!.click();
    expect(resetAll).toHaveBeenCalled();
  });

  it('formats spans and who acted', () => {
    expect([45, 720, 7200, 7500].map(span)).toEqual(['45 s', '12 m', '2 h', '2 h 5 m']);
    expect(byWhom('system')).toBe('by the schedule');
    expect(byWhom('dkim')).toBe('by dkim');
  });
});
