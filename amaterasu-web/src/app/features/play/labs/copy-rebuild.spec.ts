import { TestBed } from '@angular/core/testing';
import { HttpErrorResponse } from '@angular/common/http';
import { of, throwError } from 'rxjs';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { PlayApiService } from '../data/play-api.service';
import { CopyRebuild, rebuildConfirm } from './copy-rebuild';

describe('CopyRebuild', () => {
  let api: jasmine.SpyObj<PlayApiService>;
  let confirm: jasmine.SpyObj<ConfirmService>;
  let toast: jasmine.SpyObj<ToastService>;
  let rebuild: CopyRebuild;

  beforeEach(() => {
    api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['environmentAction']);
    confirm = jasmine.createSpyObj<ConfirmService>('ConfirmService', ['open']);
    toast = jasmine.createSpyObj<ToastService>('ToastService', ['success', 'show']);
    TestBed.configureTestingModule({
      providers: [
        { provide: PlayApiService, useValue: api },
        { provide: ConfirmService, useValue: confirm },
        { provide: ToastService, useValue: toast },
      ],
    });
    rebuild = TestBed.inject(CopyRebuild);
  });

  it('says what goes and what stays, and who works in the copy', () => {
    expect(rebuildConfirm({ target: 'shared', label: 'Shared copy', server: 'pve-a' }).message)
      .toBe('Shared copy is destroyed and started again fresh from its images and templates on pve-a. Scores and answers stay; '
        + 'anything changed inside the copy is lost. Everyone in this lab works in it.');
    expect(rebuildConfirm({ target: 'solo', label: 'Solo copy', members: 1 }).message).toContain('1 person works in it');
    expect(rebuildConfirm({ target: 'team:t1', label: 'Red', usedBy: 'ana and ben' }).message).toContain('Used by ana and ben.');
  });

  it('does nothing when the confirm step is cancelled', async () => {
    confirm.open.and.returnValue(of('cancel'));
    const busy = jasmine.createSpy('busy');
    expect(await rebuild.run('r1', { target: 'solo', label: 'Solo copy' }, busy)).toBeNull();
    expect(api.environmentAction).not.toHaveBeenCalled();
    expect(busy).not.toHaveBeenCalled();
  });

  it('rebuilds and reports either way', async () => {
    confirm.open.and.returnValue(of('confirm'));
    api.environmentAction.and.returnValue(of({ successful: true, message: 'Copy rebuilt', environment: null }));
    const busy = jasmine.createSpy('busy');
    expect(await rebuild.run('r1', { target: 'solo', label: 'Solo copy' }, busy)).toEqual(jasmine.objectContaining({ successful: true }));
    expect(api.environmentAction).toHaveBeenCalledWith('r1', 'rebuild', 'solo');
    expect(toast.success).toHaveBeenCalledWith('Solo copy: Copy rebuilt');
    expect(busy.calls.allArgs()).toEqual([[true], [false]]);

    api.environmentAction.and.returnValue(throwError(() => new HttpErrorResponse({ status: 400,
      error: { message: 'Another action is already running for this lab', data: { successful: false, message: 'x', environment: null } } })));
    expect(await rebuild.run('r1', { target: 'solo', label: 'Solo copy' })).toEqual(jasmine.objectContaining({ successful: false }));
    expect(toast.show).toHaveBeenCalledWith('Solo copy: Another action is already running for this lab', 'bad', 6000);
  });
});
