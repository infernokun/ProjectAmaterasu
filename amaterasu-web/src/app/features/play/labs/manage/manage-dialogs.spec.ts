import { Type } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { MAT_DIALOG_DATA, MatDialogRef } from '@angular/material/dialog';
import { of } from 'rxjs';
import { LabManageApi } from './lab-manage-api.service';
import {
  AcceptAnswerDialogComponent, CreditDialogComponent, GiveAttemptsDialogComponent, PlayerStatusDialogComponent, ResetAllDialogComponent,
  ResetDialogComponent, StartOverDialogComponent, othersText,
} from './manage-dialogs';
import { PlayerCopy } from './lab-manage.models';

describe('Lab management dialogs', () => {
  let api: jasmine.SpyObj<LabManageApi>;
  let ref: { close: jasmine.Spy };

  function create<T>(component: Type<T>, data: unknown) {
    api = jasmine.createSpyObj<LabManageApi>('LabManageApi', ['credit', 'acceptAnswer', 'reset', 'giveAttempts', 'startOver', 'setStatus',
      'resetAll']);
    ref = { close: jasmine.createSpy('close') };
    TestBed.configureTestingModule({
      imports: [component],
      providers: [
        { provide: LabManageApi, useValue: api },
        { provide: MatDialogRef, useValue: ref },
        { provide: MAT_DIALOG_DATA, useValue: data },
      ],
    });
    const fixture = TestBed.createComponent(component);
    fixture.detectChanges();
    return fixture;
  }

  const type = (input: HTMLInputElement, value: string) => {
    input.value = value;
    input.dispatchEvent(new Event('input'));
  };

  it('gives full credit for a near miss with the reason filled in', async () => {
    const fixture = create(CreditDialogComponent, {
      labId: 'r1', teamCredit: 'SHARED_SOLVES', submissionId: 'a1:0', userId: 'u2', username: 'hwalsh', teamName: 'Night Owls',
      questionId: 'q1', questionTitle: 'Find the admin', questionPoints: 50, answer: 'admin',
      nearMiss: { flagId: 'f1', flag: 'Admin', reasons: ['Wrong letter case'] },
    });
    const el = fixture.nativeElement as HTMLElement;
    expect(el.textContent).toContain('It counts for Night Owls too');
    const reason = [...el.querySelectorAll<HTMLInputElement>('input.input')].pop()!;
    expect(reason.value).toBe('Near miss: wrong letter case');
    api.credit.and.returnValue(of({ data: {} as never, message: 'hwalsh gets 50 pts' }));
    (el.querySelector('button[type=submit]') as HTMLButtonElement).click();
    expect(api.credit).toHaveBeenCalledWith('r1', { submissionId: 'a1:0', points: null, reason: 'Near miss: wrong letter case' });
    await fixture.whenStable();
    expect(ref.close).toHaveBeenCalledWith('hwalsh gets 50 pts');
  });

  it('gives a custom amount and needs a reason', () => {
    const fixture = create(CreditDialogComponent, {
      labId: 'r1', teamCredit: 'SEE_TEAMMATES', userId: 'u2', username: 'hwalsh', teamName: null, questionId: 'q1',
      questionTitle: 'Find the admin', questionPoints: 50,
    });
    const el = fixture.nativeElement as HTMLElement;
    const submit = el.querySelector('button[type=submit]') as HTMLButtonElement;
    expect(submit.disabled).toBeTrue();
    const custom = el.querySelector<HTMLInputElement>('input[type=checkbox]')!;
    custom.checked = true;
    custom.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    type(el.querySelector<HTMLInputElement>('input[type=number]')!, '20');
    type([...el.querySelectorAll<HTMLInputElement>('input.input')].pop()!, 'Half right');
    fixture.detectChanges();
    expect(submit.textContent).toContain('Give 20 pts');
    api.credit.and.returnValue(of({ data: {} as never, message: 'ok' }));
    submit.click();
    expect(api.credit).toHaveBeenCalledWith('r1', { userId: 'u2', questionId: 'q1', points: 20, reason: 'Half right' });
  });

  it('accepts an answer and credits everyone who gave it by default', () => {
    const fixture = create(AcceptAnswerDialogComponent, {
      labId: 'r1', questionId: 'q1', questionTitle: 'Find the admin', answer: ' administrator ', players: 2,
    });
    const el = fixture.nativeElement as HTMLElement;
    expect(el.textContent).toContain('(2 players)');
    type([...el.querySelectorAll<HTMLInputElement>('input.input')].pop()!, 'Also the account name');
    fixture.detectChanges();
    api.acceptAnswer.and.returnValue(of({ data: {} as never, message: 'Accepted' }));
    (el.querySelector('button[type=submit]') as HTMLButtonElement).click();
    expect(api.acceptAnswer).toHaveBeenCalledWith('r1', {
      questionId: 'q1', answer: 'administrator', caseSensitive: true, creditExisting: true, reason: 'Also the account name',
    });
  });

  it('resets the whole lab only once the name is typed', () => {
    const fixture = create(ResetDialogComponent, { labId: 'r1', userId: 'u2', username: 'hwalsh' });
    const el = fixture.nativeElement as HTMLElement;
    const [reason, name] = [...el.querySelectorAll<HTMLInputElement>('input.input')];
    const submit = el.querySelector('button[type=submit]') as HTMLButtonElement;
    type(reason, 'Start over');
    fixture.detectChanges();
    expect(submit.disabled).toBeTrue();
    type(name, 'hwalsh');
    fixture.detectChanges();
    expect(submit.disabled).toBeFalse();
    api.reset.and.returnValue(of({ data: {} as never, message: 'Reset' }));
    submit.click();
    expect(api.reset).toHaveBeenCalledWith('r1', { userId: 'u2', questionId: null, reason: 'Start over' });
  });

  it('resets one question without typing the name', () => {
    const fixture = create(ResetDialogComponent, {
      labId: 'r1', userId: 'u2', username: 'hwalsh', questionId: 'q1', questionTitle: 'Find the admin', pointsChange: 10,
    });
    const el = fixture.nativeElement as HTMLElement;
    expect(el.textContent).toContain('(+10 pts)');
    type(el.querySelector<HTMLInputElement>('input.input')!, 'Hint was wrong');
    fixture.detectChanges();
    expect((el.querySelector('button[type=submit]') as HTMLButtonElement).disabled).toBeFalse();
  });

  const text = (fixture: { nativeElement: HTMLElement }) => fixture.nativeElement.textContent!.replace(/\s+/g, ' ');
  const submitButton = (fixture: { nativeElement: HTMLElement }) =>
    fixture.nativeElement.querySelector('button[type=submit]') as HTMLButtonElement;

  it('gives a locked-out player another try and says what stays', async () => {
    const fixture = create(GiveAttemptsDialogComponent, {
      labId: 'r1', userId: 'u2', username: 'hwalsh', questionId: 'q1', questionTitle: 'Find the admin', attempts: 3, attemptLimit: 3,
      lockedOut: true,
    });
    const el = fixture.nativeElement as HTMLElement;
    expect(el.querySelector('h2')!.textContent).toBe('Give another try');
    expect(text(fixture)).toContain('has used 3 of 3 attempts on Find the admin and cannot answer it any more');
    expect(text(fixture)).toContain('hwalsh gets 1 more attempt on Find the admin: 3 of 4 used');
    expect(text(fixture)).toContain('answers, hints and score stay');
    expect(submitButton(fixture).disabled).toBeTrue();
    type([...el.querySelectorAll<HTMLInputElement>('input.input')].pop()!, 'Typo in the flag');
    fixture.detectChanges();
    api.giveAttempts.and.returnValue(of({ data: {} as never, message: 'hwalsh has 1 more attempt' }));
    submitButton(fixture).click();
    expect(api.giveAttempts).toHaveBeenCalledWith('r1', { userId: 'u2', questionId: 'q1', extra: 1, reason: 'Typo in the flag' });
    await fixture.whenStable();
    expect(ref.close).toHaveBeenCalledWith('hwalsh has 1 more attempt');
  });

  it('gives more headroom before a player runs out, and keeps the count in range', () => {
    const fixture = create(GiveAttemptsDialogComponent, {
      labId: 'r1', userId: 'u2', username: 'hwalsh', questionId: 'q1', questionTitle: 'Find the admin', attempts: 1, attemptLimit: 3,
      lockedOut: false,
    });
    const el = fixture.nativeElement as HTMLElement;
    expect(el.querySelector('h2')!.textContent).toBe('Give more attempts');
    type(el.querySelector<HTMLInputElement>('input[type=number]')!, '3');
    type([...el.querySelectorAll<HTMLInputElement>('input.input')].pop()!, 'Long question');
    fixture.detectChanges();
    expect(text(fixture)).toContain('1 of 6 used');
    expect(submitButton(fixture).textContent).toContain('Give 3 more');
    type(el.querySelector<HTMLInputElement>('input[type=number]')!, '0');
    fixture.detectChanges();
    expect(submitButton(fixture).disabled).toBeTrue();
  });

  const ownCopy: PlayerCopy = { target: 'team:t1', label: "Night Owls's copy", status: 'RUNNING', deployed: true, server: 'pve-a',
    others: 0, otherNames: [] };

  it('starts a player over and rebuilds a copy only they use by default', async () => {
    const fixture = create(StartOverDialogComponent, { labId: 'r1', userId: 'u2', username: 'hwalsh', points: 40, copy: ownCopy });
    const el = fixture.nativeElement as HTMLElement;
    const rebuild = el.querySelector<HTMLInputElement>('input[type=checkbox]')!;
    expect(rebuild.checked).toBeTrue();
    expect(text(fixture)).toContain('Only hwalsh works in it, on pve-a');
    expect(text(fixture)).toContain("Night Owls's copy is destroyed and started again fresh on pve-a");
    expect(text(fixture)).toContain('(-40 pts)');
    const [reason, name] = [...el.querySelectorAll<HTMLInputElement>('input.input')];
    type(reason, 'Broke the box');
    fixture.detectChanges();
    expect(submitButton(fixture).disabled).toBeTrue();
    type(name, 'hwalsh');
    fixture.detectChanges();
    expect(submitButton(fixture).textContent).toContain('Start over and rebuild');
    api.startOver.and.returnValue(of({ data: { rebuilt: false } as never, message: 'hwalsh starts over, but their copy was not rebuilt' }));
    submitButton(fixture).click();
    expect(api.startOver).toHaveBeenCalledWith('r1', { userId: 'u2', reason: 'Broke the box', rebuildCopy: true });
    await fixture.whenStable();
    expect(ref.close).toHaveBeenCalledWith({ message: 'hwalsh starts over, but their copy was not rebuilt', rebuildFailed: true });
  });

  it('leaves a shared copy alone by default and names who else works in it', () => {
    const fixture = create(StartOverDialogComponent, { labId: 'r1', userId: 'u2', username: 'hwalsh', points: 40,
      copy: { ...ownCopy, target: 'solo', label: 'Solo copy', others: 5, otherNames: ['ana', 'ben'] } });
    const el = fixture.nativeElement as HTMLElement;
    const rebuild = el.querySelector<HTMLInputElement>('input[type=checkbox]')!;
    expect(rebuild.checked).toBeFalse();
    expect(text(fixture)).toContain('Shared: ana, ben and 3 others also work in it');
    expect(text(fixture)).not.toContain('is destroyed');
    rebuild.checked = true;
    rebuild.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    expect(text(fixture)).toContain('Solo copy is destroyed and started again fresh');
  });

  it('cannot rebuild a copy with nothing deployed', () => {
    const fixture = create(StartOverDialogComponent, { labId: 'r1', userId: 'u2', username: 'hwalsh', points: 0,
      copy: { ...ownCopy, deployed: false, status: 'NOT_RUNNING', server: null } });
    const rebuild = (fixture.nativeElement as HTMLElement).querySelector<HTMLInputElement>('input[type=checkbox]')!;
    expect(rebuild.disabled).toBeTrue();
    expect(rebuild.checked).toBeFalse();
    expect(text(fixture)).toContain('nothing to rebuild');
  });

  it('removes a player, or bans them, with a reason', () => {
    const fixture = create(PlayerStatusDialogComponent, { labId: 'r1', userId: 'u2', username: 'hwalsh', current: 'JOINED', to: 'out' });
    const el = fixture.nativeElement as HTMLElement;
    expect(el.querySelector('h2')!.textContent).toBe('Remove hwalsh from this lab?');
    expect(text(fixture)).toContain('can no longer answer, unlock hints, run checks or reach the lab\'s copies');
    expect(submitButton(fixture).disabled).toBeTrue();
    [...el.querySelectorAll<HTMLButtonElement>('[role=radio]')].find(b => b.textContent === 'Ban')!.click();
    fixture.detectChanges();
    expect(el.querySelector('h2')!.textContent).toBe('Ban hwalsh from this lab?');
    expect(text(fixture)).toContain('cannot be put on one of this lab\'s teams');
    type(el.querySelector<HTMLInputElement>('input.input')!, 'Shared answers');
    fixture.detectChanges();
    api.setStatus.and.returnValue(of({ data: {} as never, message: 'hwalsh was banned' }));
    submitButton(fixture).click();
    expect(api.setStatus).toHaveBeenCalledWith('r1', 'u2', 'BANNED', 'Shared answers');
  });

  it('lifts a ban', () => {
    const fixture = create(PlayerStatusDialogComponent, { labId: 'r1', userId: 'u2', username: 'hwalsh', current: 'BANNED', to: 'in' });
    const el = fixture.nativeElement as HTMLElement;
    expect(el.querySelector('h2')!.textContent).toBe('Let hwalsh back in?');
    expect(el.querySelector('[role=radiogroup]')).toBeNull();
    expect(submitButton(fixture).textContent).toContain('Lift ban');
    type(el.querySelector<HTMLInputElement>('input.input')!, 'Appeal accepted');
    fixture.detectChanges();
    api.setStatus.and.returnValue(of({ data: {} as never, message: 'back' }));
    submitButton(fixture).click();
    expect(api.setStatus).toHaveBeenCalledWith('r1', 'u2', 'JOINED', 'Appeal accepted');
  });

  it('names who else uses a copy', () => {
    expect(othersText({ others: 1, otherNames: ['ana'] })).toBe('ana');
    expect(othersText({ others: 2, otherNames: ['ana', 'ben'] })).toBe('ana and ben');
    expect(othersText({ others: 4, otherNames: ['ana', 'ben'] })).toBe('ana, ben and 2 others');
    expect(othersText({ others: 3, otherNames: [] })).toBe('3 other people');
  });

  it("resets everyone's progress only with a reason and the lab's name typed", async () => {
    const fixture = create(ResetAllDialogComponent, { labId: 'r1', roomName: 'Pivot' });
    const el = fixture.nativeElement as HTMLElement;
    const submit = el.querySelector('button[type=submit]') as HTMLButtonElement;
    expect(el.textContent).toContain('past sessions stay');
    type(el.querySelector<HTMLInputElement>('input.reason')!, 'Dry run before the event');
    fixture.detectChanges();
    expect(submit.disabled).toBeTrue();
    type(el.querySelector<HTMLInputElement>('input.typed')!, 'pivot');
    fixture.detectChanges();
    expect(submit.disabled).toBeTrue();
    type(el.querySelector<HTMLInputElement>('input.typed')!, 'Pivot');
    fixture.detectChanges();
    expect(submit.disabled).toBeFalse();
    api.resetAll.and.returnValue(of({ data: { players: 4, answers: 9, teamAwards: 1 }, message: 'Reset progress for 4 players in Pivot' }));
    submit.click();
    expect(api.resetAll).toHaveBeenCalledWith('r1', 'Dry run before the event');
    await fixture.whenStable();
    expect(ref.close).toHaveBeenCalledWith('Reset progress for 4 players in Pivot');
  });

  it('never resets all progress without a lab name to type', () => {
    const fixture = create(ResetAllDialogComponent, { labId: 'r1', roomName: '' });
    const el = fixture.nativeElement as HTMLElement;
    type(el.querySelector<HTMLInputElement>('input.reason')!, 'Dry run');
    fixture.detectChanges();
    expect((el.querySelector('button[type=submit]') as HTMLButtonElement).disabled).toBeTrue();
  });
});
