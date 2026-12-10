import { Clipboard } from '@angular/cdk/clipboard';
import { HttpErrorResponse } from '@angular/common/http';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { of, Subject, throwError } from 'rxjs';
import { LabStatus } from '../../../enums/lab-status.enum';
import { LabType } from '../../../enums/lab-type.enum';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { SessionStore } from '../../../core/stores/session.store';
import { PlayApiService } from '../data/play-api.service';
import { LabAccess } from '../data/play.models';
import { signal } from '@angular/core';
import { ACCESS_VERSION } from './access-version';
import { LabAccessComponent } from './lab-access.component';

describe('LabAccessComponent', () => {
  let fixture: ComponentFixture<LabAccessComponent>;
  let api: jasmine.SpyObj<PlayApiService>;
  let clipboard: jasmine.SpyObj<Clipboard>;

  const tracker = (address: string | null, vms?: object[]) => new LabTracker({
    id: 'lt1', labStatus: LabStatus.ACTIVE, labStarted: { name: 'Pivot', labType: LabType.VIRTUAL_MACHINE },
    vms: vms ?? [
      { vmid: 105, name: 'red-fox-pivot-tpl-bastion', status: 'running', role: 'bastion', ciuser: 'player', guestAgent: true,
        ready: !!address, accessAddress: address, uplinkBridge: 'vmbr0', labSubnet: '172.16.0.0/24' },
      { vmid: 106, name: 'red-fox-pivot-tpl-target', status: 'running', guestAgent: true, ready: true },
    ],
  });

  const version = signal(0);

  function render(current: LabTracker, compact = false) {
    version.set(0);
    api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['access']);
    api.access.and.returnValue(of({ username: 'player', password: 'k7mq-x3vt-9hwp-r2nd', address: '10.0.0.42',
      labSubnet: '172.16.0.0/24', bastion: 'red-fox-pivot-tpl-bastion' }));
    clipboard = jasmine.createSpyObj<Clipboard>('Clipboard', ['copy']);
    clipboard.copy.and.returnValue(true);
    TestBed.configureTestingModule({
      imports: [LabAccessComponent],
      providers: [{ provide: PlayApiService, useValue: api }, { provide: Clipboard, useValue: clipboard },
        { provide: ACCESS_VERSION, useValue: version }, { provide: SessionStore, useValue: { canRun: () => false } }],
    });
    fixture = TestBed.createComponent(LabAccessComponent);
    fixture.componentRef.setInput('tracker', current);
    fixture.componentRef.setInput('compact', compact);
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const button = (label: string) => Array.from(el().querySelectorAll('button')).find(b => b.textContent?.trim() === label);
  const settle = async () => {
    await fixture.whenStable();
    fixture.detectChanges();
  };

  it('shows the SSH command for the bastion with a copy button and tips', () => {
    render(tracker('10.0.0.42'));
    expect(el().textContent).toContain('SSH access');
    expect(el().textContent).toContain('ssh player@10.0.0.42');
    expect(el().querySelector('[aria-label="Copy SSH command"]')).not.toBeNull();
    expect(el().textContent).toContain('172.16.0.0/24');
    expect(el().textContent).toContain('ssh -J player@10.0.0.42 user@<lab-host>');
    expect(el().textContent).toContain('ssh -L 8080:<lab-host>:80 player@10.0.0.42');
  });

  it('puts a bastion SSH port other than 22 in the command and the tips', () => {
    render(tracker('192.168.1.20', [
      { vmid: 105, name: 'red-fox-pivot-tpl-bastion', status: 'running', role: 'bastion', ciuser: 'player',
        accessAddress: '192.168.1.20', accessPort: 2022, labSubnet: '172.16.0.0/24' },
    ]));
    expect(el().textContent).toContain('ssh -p 2022 player@192.168.1.20');
    expect(el().textContent).toContain('ssh -J player@192.168.1.20:2022 user@<lab-host>');
    expect(el().textContent).toContain('ssh -p 2022 -L 8080:<lab-host>:80 player@192.168.1.20');
  });

  it('leaves port 22 out of the command', () => {
    render(tracker('10.0.0.42', [
      { vmid: 105, name: 'b', status: 'running', role: 'bastion', ciuser: 'player', accessAddress: '10.0.0.42', accessPort: 22 },
    ]));
    expect(el().textContent).toContain('ssh player@10.0.0.42');
    expect(el().textContent).not.toContain('-p 22');
  });

  it('waits for the bastion address', () => {
    render(tracker(null));
    expect(el().textContent).toContain("Waiting for the bastion's address");
    expect(el().textContent).not.toContain('ssh player@');
  });

  it('fetches the password only when asked, then shows and hides it', async () => {
    render(tracker('10.0.0.42'), true);
    expect(api.access).not.toHaveBeenCalled();
    expect(el().textContent).not.toContain('k7mq-x3vt-9hwp-r2nd');
    expect(el().textContent).not.toContain('ssh -J');

    button('Show')!.click();
    await settle();
    expect(api.access).toHaveBeenCalledWith('lt1');
    expect(el().querySelector('[data-testid="password"]')!.textContent).toContain('k7mq-x3vt-9hwp-r2nd');

    button('Hide')!.click();
    fixture.detectChanges();
    expect(el().textContent).not.toContain('k7mq-x3vt-9hwp-r2nd');
  });

  it('reads a shown password again when the copy changes on the server, keeping it shown', async () => {
    render(tracker('10.0.0.42'), true);
    button('Show')!.click();
    await settle();
    api.access.and.returnValue(of({ username: 'player', password: 'new-rotated-pass', address: '10.0.0.42', labSubnet: null, bastion: null }));
    version.set(1);
    fixture.detectChanges();
    await settle();
    expect(api.access).toHaveBeenCalledTimes(2);
    expect(el().querySelector('[data-testid="password"]')!.textContent).toContain('new-rotated-pass');
  });

  it('asks for nothing on a server change while no password was read', async () => {
    render(tracker('10.0.0.42'), true);
    version.set(1);
    fixture.detectChanges();
    await settle();
    expect(api.access).not.toHaveBeenCalled();
  });

  it("follows the viewer's current copy: another copy drops the old password", async () => {
    render(tracker('10.0.0.42'), true);
    button('Show')!.click();
    await settle();
    fixture.componentRef.setInput('tracker', new LabTracker({ ...tracker('10.0.0.42'), id: 'lt2' }));
    fixture.detectChanges();
    await settle();
    expect(el().textContent).not.toContain('k7mq-x3vt-9hwp-r2nd');
    button('Show')!.click();
    await settle();
    expect(api.access).toHaveBeenCalledWith('lt2');
  });

  it('copies the password without showing it', async () => {
    render(tracker('10.0.0.42'));
    button('Copy')!.click();
    // Not whenStable: it would also wait out the 1.5 s "Copied" timer
    await new Promise(resolve => setTimeout(resolve));
    fixture.detectChanges();
    expect(clipboard.copy).toHaveBeenCalledWith('k7mq-x3vt-9hwp-r2nd');
    expect(el().textContent).not.toContain('k7mq-x3vt-9hwp-r2nd');
    expect(button('Copied')).toBeDefined();
  });

  it('offers the VM login when a lab has a cloud-init user but no bastion', () => {
    render(tracker(null, [{ vmid: 107, name: 'player-box', status: 'running', ciuser: 'player' }]));
    expect(el().textContent).toContain('VM login');
    expect(el().textContent).not.toContain('SSH access');
  });

  describe('on a Docker copy', () => {
    const docker = (bastion: object | null) => new LabTracker({
      id: 'lt2', labStatus: LabStatus.ACTIVE, labStarted: { name: 'Pivot (Docker)', labType: LabType.DOCKER_COMPOSE },
      services: [{ name: 'lt2-bastion-1', service: 'bastion', state: 'running' }], dockerBastion: bastion,
    });

    it('shows the published port in the command and tips, with the lab networks', () => {
      render(docker({ name: 'bastion', accessAddress: '192.168.20.11', accessPort: 22004, labSubnet: '10.200.3.0/24',
        username: 'player' }));
      expect(el().textContent).toContain('SSH access');
      expect(el().textContent).toContain('through bastion');
      expect(el().textContent).toContain('ssh -p 22004 player@192.168.20.11');
      expect(el().textContent).toContain('ssh -J player@192.168.20.11:22004 user@<lab-host>');
      expect(el().textContent).toContain('ssh -p 22004 -L 8080:<lab-host>:80 player@192.168.20.11');
      expect(el().textContent).toContain('10.200.3.0/24');
      expect(el().querySelector('[data-testid="password"]')!.textContent).toContain('••••');
    });

    it('reveals the copy\'s password only on request', async () => {
      render(docker({ name: 'bastion', accessAddress: '192.168.20.11', accessPort: 22004, username: 'player' }));
      expect(api.access).not.toHaveBeenCalled();
      button('Show')!.click();
      await settle();
      expect(api.access).toHaveBeenCalledWith('lt2');
      expect(el().querySelector('[data-testid="password"]')!.textContent).toContain('k7mq-x3vt-9hwp-r2nd');
    });

    it('shows nothing while the agent publishes no bastion', () => {
      render(docker(null));
      expect(el().textContent?.trim()).toBe('');
    });

    describe('with player logins', () => {
      const own = () => new LabTracker({
        id: 'lt3', labStatus: LabStatus.ACTIVE, labStarted: { name: 'Log Detective', labType: LabType.DOCKER_COMPOSE },
        services: [{ name: 'lt3-bastion-1', service: 'bastion', state: 'running' }], playerLogins: true,
        dockerBastion: { name: 'bastion', accessAddress: '192.168.20.11', accessPort: 22004, username: 'player' },
      });

      it('prepares the player\'s own login at once and shows their username, not the shared one', async () => {
        const reply = new Subject<LabAccess>();
        api = jasmine.createSpyObj<PlayApiService>('PlayApiService', ['access']);
        api.access.and.returnValue(reply);
        TestBed.configureTestingModule({
          imports: [LabAccessComponent],
          providers: [{ provide: PlayApiService, useValue: api }, { provide: Clipboard, useValue: jasmine.createSpyObj('Clipboard', ['copy']) },
            { provide: SessionStore, useValue: { canRun: () => false } }],
        });
        fixture = TestBed.createComponent(LabAccessComponent);
        fixture.componentRef.setInput('tracker', own());
        fixture.detectChanges();

        expect(api.access).toHaveBeenCalledOnceWith('lt3');
        expect(el().querySelector('[data-testid="preparing"]')!.textContent).toContain('Preparing your login');
        expect(el().querySelector('[data-testid="user"]')).toBeNull();

        reply.next({ username: 'p-ana', password: 'w2ce-8kfa-q4nr-z7dx', address: '192.168.20.11', port: 22004,
          labSubnet: null, bastion: 'bastion', personal: true });
        reply.complete();
        await settle();
        expect(el().querySelector('[data-testid="preparing"]')).toBeNull();
        expect(el().querySelector('[data-testid="user"]')!.textContent).toBe('p-ana');
        expect(el().textContent).toContain('ssh -p 22004 p-ana@192.168.20.11');
        expect(el().textContent).toContain('yours alone');
        // Fetched already: showing it makes no second call
        button('Show')!.click();
        await settle();
        expect(api.access).toHaveBeenCalledTimes(1);
        expect(el().querySelector('[data-testid="password"]')!.textContent).toContain('w2ce-8kfa-q4nr-z7dx');
      });

      it('keeps the shared login for staff', async () => {
        render(own());
        await settle();
        expect(api.access).toHaveBeenCalledOnceWith('lt3');
        expect(el().querySelector('[data-testid="user"]')!.textContent).toBe('player');
        expect(el().textContent).not.toContain('yours alone');
      });

      it('says why when the login could not be prepared', async () => {
        render(own());
        api.access.and.returnValue(throwError(() => new Error('down')));
        fixture.componentRef.setInput('tracker', new LabTracker({ ...own(), id: 'lt4' }));
        fixture.detectChanges();
        await settle();
        expect(el().querySelector('[role="alert"]')!.textContent).toContain('Your login could not be prepared');
      });

      describe('when the server says why', () => {
        const refused = () => throwError(() => new HttpErrorResponse({ status: 502,
          error: { message: 'dock-01 refused the login: useradd exited 1' } }));

        function failWith(runner: boolean) {
          TestBed.overrideProvider(SessionStore, { useValue: { canRun: () => runner } });
          render(own());
          api.access.and.returnValue(refused());
          fixture.componentRef.setInput('tracker', new LabTracker({ ...own(), id: 'lt4' }));
          fixture.detectChanges();
        }

        it('gives players a plain message', async () => {
          failWith(false);
          await settle();
          expect(el().querySelector('[role="alert"]')!.textContent?.trim()).toBe('Your login could not be prepared. Try again in a minute.');
        });

        it('gives staff the server text', async () => {
          failWith(true);
          await settle();
          expect(el().querySelector('[role="alert"]')!.textContent).toContain('useradd exited 1');
        });
      });
    });
  });

  it('shows nothing for a lab without a login', () => {
    render(tracker(null, [{ vmid: 107, name: 'cirros', status: 'running' }]));
    expect(el().textContent?.trim()).toBe('');
  });
});
