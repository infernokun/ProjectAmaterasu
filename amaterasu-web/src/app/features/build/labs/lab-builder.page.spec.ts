import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { of } from 'rxjs';
import { LabStatus } from '../../../enums/lab-status.enum';
import { LabType } from '../../../enums/lab-type.enum';
import { ServerType } from '../../../enums/server-type.enum';
import { LabsStore } from '../../../core/stores/labs.store';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { ServersService } from '../../admin/servers/servers.service';
import { CatalogLab, LabBuilderService } from './lab-builder.service';
import { LabBuilderPage } from './lab-builder.page';

describe('LabBuilderPage copy lifetime', () => {
  let fixture: ComponentFixture<LabBuilderPage>;
  let api: jasmine.SpyObj<LabBuilderService>;
  // The page never settles for whenStable; a few turns load the lab and its templates
  const settle = async () => {
    for (let i = 0; i < 3; i++) {
      await new Promise(resolve => setTimeout(resolve));
      fixture.detectChanges();
    }
  };

  const vmLab = (patch: Partial<CatalogLab> = {}): CatalogLab => ({
    id: 'lab1', name: 'Hunt', description: '', version: '1.0.0', capacity: 4, labType: LabType.VIRTUAL_MACHINE, ready: true,
    published: false, vmIds: [9001], createdBy: null, updatedAt: null,
    copyLifetime: { lifetimeMinutes: 60, idlePauseMinutes: null, extendMinutes: 15, maxExtensions: 2 }, ...patch,
  });

  beforeEach(async () => {
    api = jasmine.createSpyObj<LabBuilderService>('LabBuilderService', [
      'servers', 'lab', 'templates', 'networks', 'networkCards', 'validateYaml', 'checkOnServer', 'composeFile', 'uploadCompose', 'create',
      'update', 'publish', 'unpublish',
    ]);
    api.servers.and.returnValue(of([{
      id: 'pve-a', name: 'pve-a', ipAddress: '10.0.0.1', port: 8006, serverType: ServerType.PROXMOX, noNewLabs: false, dockerConnection: null,
      stats: { status: LabStatus.ACTIVE, totalRam: 32, usedRam: 8, availableRam: 24, cpu: 8, cpuUsagePercent: 10,
        totalDiskSpace: 500, usedDiskSpace: 100, availableDiskSpace: 400, uptime: 100 },
    }]));
    api.lab.and.returnValue(of(vmLab()));
    api.templates.and.returnValue(of([{ vmid: 9001, name: 'kali', cpus: 2, maxmem: 4 * 1024 ** 3 }]));
    api.networks.and.returnValue(of([]));
    api.update.and.callFake((_id, request) => of(vmLab({ copyLifetime: request.copyLifetime })));
    TestBed.configureTestingModule({
      imports: [LabBuilderPage],
      providers: [
        provideRouter([]),
        { provide: LabBuilderService, useValue: api },
        { provide: LabsStore, useValue: { load: jasmine.createSpy('load') } },
        { provide: ServersService, useValue: { availability: () => of([]) } },
        { provide: ConfirmService, useValue: jasmine.createSpyObj('ConfirmService', ['open']) },
        { provide: ToastService, useValue: jasmine.createSpyObj('ToastService', ['success', 'error', 'show']) },
      ],
    });
    fixture = TestBed.createComponent(LabBuilderPage);
    fixture.componentRef.setInput('labId', 'lab1');
    fixture.detectChanges();
    await settle();
  });

  const field = (name: string) => (fixture.nativeElement as HTMLElement).querySelector<HTMLInputElement>(`input[name="${name}"]`)!;
  const type = (name: string, value: string) => {
    field(name).value = value;
    field(name).dispatchEvent(new Event('change'));
    fixture.detectChanges();
  };

  it('asks before leaving with unsaved edits', async () => {
    const confirm = TestBed.inject(ConfirmService) as jasmine.SpyObj<ConfirmService>;
    expect(fixture.componentInstance.canLeave()).toBeTrue();
    type('idlePauseMinutes', '30');
    confirm.open.and.returnValue(of('cancel'));
    expect(await fixture.componentInstance.canLeave()).toBeFalse();
    // Karma treats a real beforeunload as a page reload, so call the host listener
    const unload = new Event('beforeunload', { cancelable: true }) as BeforeUnloadEvent;
    (fixture.componentInstance as unknown as { beforeUnload(event: BeforeUnloadEvent): void }).beforeUnload(unload);
    expect(unload.defaultPrevented).toBeTrue();
  });

  it('shows the saved limits, with empty ones off', () => {
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('Copy lifetime');
    expect(field('lifetimeMinutes').value).toBe('60');
    expect(field('idlePauseMinutes').value).toBe('');
    expect(field('idlePauseMinutes').placeholder).toBe('Never');
    expect(field('extendMinutes').value).toBe('15');
    expect(field('maxExtensions').value).toBe('2');
  });

  it('saves edited limits and turns 0 into off', async () => {
    type('idlePauseMinutes', '30');
    type('maxExtensions', '0');
    expect(field('maxExtensions').value).toBe('');
    const save = [...(fixture.nativeElement as HTMLElement).querySelectorAll<HTMLButtonElement>('.page-head .btn')]
      .find(button => button.textContent!.includes('Save draft'))!;
    expect(save.disabled).toBeFalse();
    save.click();
    await settle();
    expect(api.update.calls.mostRecent().args[1].copyLifetime)
      .toEqual({ lifetimeMinutes: 60, idlePauseMinutes: 30, extendMinutes: 15, maxExtensions: null });
  });

  it('edits the Security Onion dataset and explains a bad name once the field is left', async () => {
    const el = fixture.nativeElement as HTMLElement;
    const input = field('securityOnionDataset');
    const help = () => input.closest('label')!.querySelector('.help')!;
    expect(input.value).toBe('');
    expect(help().textContent).toContain('Loaded into Security Onion while the lab runs or is paused');
    input.value = 'Dead Air';
    input.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    expect(help().classList).not.toContain('s-bad');
    input.dispatchEvent(new Event('blur'));
    fixture.detectChanges();
    expect(help().textContent).toContain('lowercase letters, digits and dashes');
    expect(input.classList).toContain('err');
    const save = [...el.querySelectorAll<HTMLButtonElement>('.page-head .btn')].find(button => button.textContent!.includes('Save draft'))!;
    expect(save.disabled).toBeTrue();
    expect(save.title).toBe('Fix the Security Onion dataset name first');

    input.value = 'dead-air';
    input.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    expect(save.disabled).toBeFalse();
    save.click();
    await settle();
    expect(api.update.calls.mostRecent().args[1].securityOnionDataset).toBe('dead-air');
  });

  it('turns player consoles on the shared copy on and saves it, off by default', async () => {
    const el = fixture.nativeElement as HTMLElement;
    const toggle = () => el.querySelector<HTMLButtonElement>('section[aria-labelledby="consoles-h"] .toggle')!;
    expect(el.querySelector('#consoles-label')!.textContent).toContain('Players may open machine consoles on the shared copy');
    expect(toggle().getAttribute('aria-pressed')).toBe('false');
    toggle().click();
    fixture.detectChanges();
    expect(toggle().getAttribute('aria-pressed')).toBe('true');
    [...el.querySelectorAll<HTMLButtonElement>('.page-head .btn')].find(button => button.textContent!.includes('Save draft'))!.click();
    await settle();
    expect(api.update.calls.mostRecent().args[1].sharedConsolesForPlayers).toBeTrue();
  });

  it('shows the saved console setting, and hides it for a lab that gives each team its own copy', () => {
    api.lab.and.returnValue(of(vmLab({ sharedConsolesForPlayers: true })));
    fixture = TestBed.createComponent(LabBuilderPage);
    fixture.componentRef.setInput('labId', 'lab1');
    fixture.componentRef.setInput('embedded', true);
    fixture.detectChanges();
    return settle().then(() => {
      const el = fixture.nativeElement as HTMLElement;
      expect(el.querySelector('section[aria-labelledby="consoles-h"] .toggle')!.getAttribute('aria-pressed')).toBe('true');
      fixture.componentRef.setInput('sharedCopy', false);
      fixture.detectChanges();
      expect(el.querySelector('section[aria-labelledby="consoles-h"]')).toBeNull();
    });
  });

  it('offers Extend settings only with a lifetime', () => {
    type('lifetimeMinutes', '');
    expect(field('extendMinutes').disabled).toBeTrue();
    expect(field('maxExtensions').disabled).toBeTrue();
  });
});
