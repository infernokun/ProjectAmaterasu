import { signal } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { LabStatus } from '../../../enums/lab-status.enum';
import { PlayApiService } from '../data/play-api.service';
import { EnvironmentView } from '../data/play.models';
import { ACCESS_VERSION } from './access-version';
import { LabMarkdownComponent } from './lab-markdown.component';

describe('LabMarkdownComponent', () => {
  let fixture: ComponentFixture<LabMarkdownComponent>;
  const scenario = '## Getting in\nConnect with `ssh {{username}}@{{address}}`. The password is {{password}}. Net {{subnet}}.\n\n<script>alert(1)</script>';
  const env = (labStatus: LabStatus): EnvironmentView => ({
    labId: 'def1', labName: 'Hunt', labType: 'VIRTUAL_MACHINE', mode: 'SHARED', status: 'RUNNING', trackerId: 't1',
    tracker: { id: 't1', labStatus, vms: [{ vmid: 1, status: 'running', role: 'bastion', ciuser: 'player', accessAddress: '10.0.0.77', labSubnet: '172.16.0.0/24' }] },
    canControl: false, note: null, copiesRunning: 1,
  });

  function render(environment: EnvironmentView | null, canSeeLogin: boolean) {
    TestBed.configureTestingModule({
      imports: [LabMarkdownComponent],
      providers: [{ provide: PlayApiService, useValue: jasmine.createSpyObj('PlayApiService', ['access']) }],
    });
    fixture = TestBed.createComponent(LabMarkdownComponent);
    fixture.componentRef.setInput('source', scenario);
    fixture.componentRef.setInput('environment', environment);
    fixture.componentRef.setInput('canSeeLogin', canSeeLogin);
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;

  it('fills placeholders from the running environment and masks the password', () => {
    render(env(LabStatus.ACTIVE), true);
    expect(el().querySelector('h3')!.textContent).toBe('Getting in');
    expect(el().querySelector('code')!.textContent).toBe('ssh player@10.0.0.77');
    expect(el().textContent).toContain('172.16.0.0/24');
    expect(el().querySelector('[data-testid="password"]')!.textContent).toContain('••••');
    expect(el().querySelector('script')).toBeNull();
    expect(el().textContent).toContain('<script>alert(1)</script>');
  });

  it('fills the port of a Docker copy\'s bastion', () => {
    TestBed.configureTestingModule({
      imports: [LabMarkdownComponent],
      providers: [{ provide: PlayApiService, useValue: jasmine.createSpyObj('PlayApiService', ['access']) }],
    });
    fixture = TestBed.createComponent(LabMarkdownComponent);
    fixture.componentRef.setInput('source', 'Run `ssh -p {{port}} {{username}}@{{address}}`; the lab is on {{subnet}}.');
    fixture.componentRef.setInput('environment', {
      ...env(LabStatus.ACTIVE), labType: 'DOCKER_COMPOSE',
      tracker: { id: 't1', labStatus: LabStatus.ACTIVE, dockerBastion: { name: 'bastion', accessAddress: '192.168.20.11',
        accessPort: 22004, labSubnet: '10.200.3.0/24', username: 'player' } },
    });
    fixture.componentRef.setInput('canSeeLogin', true);
    fixture.detectChanges();
    expect(el().querySelector('code')!.textContent).toBe('ssh -p 22004 player@192.168.20.11');
    expect(el().textContent).toContain('10.200.3.0/24');
  });

  it('says when values come while the environment is down', () => {
    render(env(LabStatus.STOPPED), true);
    expect(el().textContent).toContain('The password is available once the environment is running');
    expect(el().querySelector('code')!.textContent).toBe('ssh ‹username›@‹address›');
    expect(el().querySelector('code .ph-tag')!.getAttribute('title')).toBe('available once the environment is running');
    expect(el().querySelector('[data-testid="password"]')).toBeNull();
  });

  it('shows a player their own login name on a copy with player logins', () => {
    const api = jasmine.createSpyObj('PlayApiService', ['access']);
    api.access.and.returnValue(of({ username: 'p-ana', password: 'secret', personal: true }));
    TestBed.configureTestingModule({ imports: [LabMarkdownComponent], providers: [{ provide: PlayApiService, useValue: api }] });
    fixture = TestBed.createComponent(LabMarkdownComponent);
    fixture.componentRef.setInput('source', scenario);
    const view = env(LabStatus.ACTIVE);
    fixture.componentRef.setInput('environment', { ...view, tracker: { ...(view.tracker as object), playerLogins: true } });
    fixture.componentRef.setInput('canSeeLogin', true);
    fixture.detectChanges();
    fixture.detectChanges();
    expect(api.access).toHaveBeenCalledOnceWith('t1');
    expect(el().querySelector('code')!.textContent).toBe('ssh p-ana@10.0.0.77');
    expect(el().textContent).not.toContain('secret');
  });

  it("reads a team login again when the copy changes on the server, and follows the viewer's current copy", () => {
    const api = jasmine.createSpyObj('PlayApiService', ['access']);
    api.access.and.returnValue(of({ username: 't-red-team', password: 'secret', personal: true }));
    const version = signal(0);
    TestBed.configureTestingModule({ imports: [LabMarkdownComponent],
      providers: [{ provide: PlayApiService, useValue: api }, { provide: ACCESS_VERSION, useValue: version }] });
    fixture = TestBed.createComponent(LabMarkdownComponent);
    fixture.componentRef.setInput('source', scenario);
    const view = env(LabStatus.ACTIVE);
    const team = { ...view, tracker: { ...(view.tracker as object), playerLogins: false, teamLogin: true } };
    fixture.componentRef.setInput('environment', team);
    fixture.componentRef.setInput('canSeeLogin', true);
    fixture.detectChanges();
    fixture.detectChanges();
    expect(el().querySelector('code')!.textContent).toBe('ssh t-red-team@10.0.0.77');

    version.set(1);
    fixture.detectChanges();
    expect(api.access).toHaveBeenCalledTimes(2);
    expect(el().querySelector('code')!.textContent).toBe('ssh t-red-team@10.0.0.77');

    api.access.and.returnValue(of({ username: 'p-ana', password: 'other', personal: true }));
    fixture.componentRef.setInput('environment', { ...team, trackerId: 't9', tracker: { ...(team.tracker as object), id: 't9' } });
    fixture.detectChanges();
    fixture.detectChanges();
    expect(api.access).toHaveBeenCalledWith('t9');
    expect(el().querySelector('code')!.textContent).toBe('ssh p-ana@10.0.0.77');
  });

  it('asks for no login where the copy has a shared one or the text has no user name', () => {
    render(env(LabStatus.ACTIVE), true);
    expect(TestBed.inject(PlayApiService).access).not.toHaveBeenCalled();
  });
});

