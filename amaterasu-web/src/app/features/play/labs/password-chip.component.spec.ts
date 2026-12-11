import { HttpErrorResponse } from '@angular/common/http';
import { TestBed } from '@angular/core/testing';
import { throwError } from 'rxjs';
import { SessionStore } from '../../../core/stores/session.store';
import { PlayApiService } from '../data/play-api.service';
import { PasswordChipComponent } from './password-chip.component';

describe('PasswordChipComponent', () => {
  async function failedShow(runner: boolean): Promise<string> {
    TestBed.configureTestingModule({
      imports: [PasswordChipComponent],
      providers: [
        { provide: SessionStore, useValue: { canRun: () => runner } },
        { provide: PlayApiService, useValue: { access: () => throwError(() => new HttpErrorResponse({ status: 500, error: { message: 'Proxmox said no: qm 104 locked' } })) } },
      ],
    });
    const fixture = TestBed.createComponent(PasswordChipComponent);
    fixture.componentRef.setInput('trackerId', 'lt1');
    fixture.detectChanges();
    (fixture.nativeElement.querySelector('button') as HTMLButtonElement).click();
    await fixture.whenStable();
    fixture.detectChanges();
    return fixture.nativeElement.querySelector('[role=alert]').textContent.trim();
  }

  it('gives players plain words when the password cannot be loaded', async () => {
    expect(await failedShow(false)).toBe('The password could not be loaded. Try again in a minute.');
  });

  it('gives staff the reason', async () => {
    expect(await failedShow(true)).toContain('qm 104 locked');
  });
});
