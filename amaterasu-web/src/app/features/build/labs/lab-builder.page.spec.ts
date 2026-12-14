import { ComponentFixture, TestBed } from '@angular/core/testing';
import { Router, provideRouter } from '@angular/router';
import { of } from 'rxjs';
import { LabStatus } from '../../../enums/lab-status.enum';
import { LabType } from '../../../enums/lab-type.enum';
import { ServerType } from '../../../enums/server-type.enum';
import { LabsStore } from '../../../core/stores/labs.store';
import { ConfirmService } from '../../../shared/services/confirm.service';
import { ToastService } from '../../../shared/services/toast.service';
import { ServersService } from '../../admin/servers/servers.service';
import { Blueprint, BuilderBase, CatalogLab, LabBuilderService } from './lab-builder.service';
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

describe('LabBuilderPage base machines', () => {
  let fixture: ComponentFixture<LabBuilderPage>;
  let api: jasmine.SpyObj<LabBuilderService>;
  const el = () => fixture.nativeElement as HTMLElement;
  const settle = async () => {
    for (let i = 0; i < 4; i++) {
      await new Promise(resolve => setTimeout(resolve));
      fixture.detectChanges();
    }
  };
  const LINUX = 'amaterasu-labs/base-linux:1.0';
  const bases: BuilderBase[] = [
    { image: LINUX, id: 'linux', name: 'Linux box', description: 'Players SSH in here', role: 'bastion', files: '/home/player', port: null, accounts: true },
    { image: 'amaterasu-labs/base-web:1.0', id: 'web', name: 'Web server', description: 'Apache and PHP', role: 'service', files: '/var/www/html',
      port: '80', accounts: false },
    { image: 'amaterasu-labs/base-postgres:1.0', id: 'postgres', name: 'Database', description: 'PostgreSQL', role: 'service',
      files: '/docker-entrypoint-initdb.d', port: '5432', accounts: false },
  ];
  const box = { name: 'box', base: LINUX, role: 'bastion' as const, accounts: true, setup: null, files: [] };
  const blueprint = (patch: Partial<Blueprint> = {}): Blueprint => ({
    machines: [], version: 1, builtVersion: null, builtAt: null, builtServerIds: [], images: {}, buildLog: {}, files: [], totalBytes: 0,
    changedSinceBuild: true, ready: false, compose: null, ...patch,
  });
  const machinesLab = (patch: Partial<CatalogLab> = {}): CatalogLab => ({
    id: 'lab1', name: 'Shop break-in', description: '', version: '1.0.0', capacity: 4, labType: LabType.DOCKER_COMPOSE, ready: false,
    published: false, vmIds: [], createdBy: null, updatedAt: null, machineBuilder: true, ...patch,
  });
  const button = (text: string) => [...el().querySelectorAll<HTMLButtonElement>('button')].find(b => b.textContent!.trim().startsWith(text));

  async function open(lab: CatalogLab, plan: Blueprint, room?: string) {
    api.lab.and.returnValue(of(lab));
    api.blueprint.and.returnValue(of(plan));
    fixture = TestBed.createComponent(LabBuilderPage);
    fixture.componentRef.setInput('labId', 'lab1');
    if (room) fixture.componentRef.setInput('room', room);
    fixture.detectChanges();
    await settle();
  }

  beforeEach(() => {
    api = jasmine.createSpyObj<LabBuilderService>('LabBuilderService', [
      'servers', 'lab', 'templates', 'networks', 'networkCards', 'validateYaml', 'checkOnServer', 'composeFile', 'uploadCompose', 'create',
      'update', 'publish', 'unpublish', 'bases', 'blueprint', 'saveBlueprint', 'uploadMachineFile', 'deleteMachineFile', 'build', 'room', 'useForRoom',
    ]);
    api.servers.and.returnValue(of([{
      id: 'dock-a', name: 'dock-a', ipAddress: '10.0.0.5', port: 8443, serverType: ServerType.DOCKER_HOST, noNewLabs: false, dockerConnection: 'AGENT',
      stats: { status: LabStatus.ACTIVE, totalRam: 32, usedRam: 8, availableRam: 24, cpu: 8, cpuUsagePercent: 10,
        totalDiskSpace: 500, usedDiskSpace: 100, availableDiskSpace: 400, uptime: 100 },
    }]));
    api.bases.and.returnValue(of(bases));
    api.room.and.returnValue(of({ id: 'r1', name: 'Winter Range', environmentMode: 'NONE' as const }));
    api.useForRoom.and.returnValue(of({}));
    TestBed.configureTestingModule({
      imports: [LabBuilderPage],
      providers: [
        provideRouter([]),
        { provide: LabBuilderService, useValue: api },
        { provide: LabsStore, useValue: { load: jasmine.createSpy('load') } },
        { provide: ServersService, useValue: { availability: () => of([]) } },
        { provide: ConfirmService, useValue: jasmine.createSpyObj('ConfirmService', ['open']) },
        { provide: ToastService, useValue: jasmine.createSpyObj('ToastService', ['success', 'error', 'show', 'info']) },
      ],
    });
  });

  it('replaces the compose editor with machines and offers starters', async () => {
    await open(machinesLab(), blueprint());
    expect(el().querySelector('amaterasu-monaco-editor')).toBeNull();
    expect(el().querySelector('#tpl-h')).toBeNull();
    expect(el().querySelector('#val-h')).toBeNull();
    expect(el().querySelector('#build-h')).not.toBeNull();
    expect(el().querySelector('#life-h')).not.toBeNull();
    expect(el().querySelector('#spec-h')).not.toBeNull();
    expect([...el().querySelectorAll('.starter strong')].map(s => s.textContent!.trim())).toEqual(['Linux box', 'Web server', 'Database']);

    button('Web server')!.click();
    fixture.detectChanges();
    expect([...el().querySelectorAll<HTMLInputElement>('.machine-name')].map(input => input.value)).toEqual(['box', 'web']);
    expect(el().querySelector('.starter')).toBeNull();
    expect(el().textContent).toContain('Runs once as root while building, with no internet. Create users, plant hidden files, set permissions.');
    expect(el().textContent).toContain('Players SSH in here');
  });

  it('adds a machine from a base and removes one', async () => {
    await open(machinesLab(), blueprint({ machines: [box] }));
    const picks = [...el().querySelectorAll<HTMLButtonElement>('.base-pick')];
    expect(picks.map(p => p.querySelector('strong')!.textContent)).toEqual(['Linux box', 'Web server', 'Database']);
    picks[2].click();
    fixture.detectChanges();
    expect([...el().querySelectorAll<HTMLInputElement>('.machine-name')].map(input => input.value)).toEqual(['box', 'db']);
    el().querySelector<HTMLButtonElement>('[aria-label="Remove db"]')!.click();
    await settle();
    expect([...el().querySelectorAll<HTMLInputElement>('.machine-name')].map(input => input.value)).toEqual(['box']);
  });

  it('lists placed files with owner and mode, and takes one out', async () => {
    await open(machinesLab(), blueprint({
      machines: [{ ...box, files: [{ id: 'f1', path: '/usr/local/bin/backup', owner: 'root', mode: '4755' }, { id: 'f2', path: '/home/player/n', owner: 'alice', mode: null }] }],
      files: [{ id: 'f1', name: 'backup', contentType: null, size: 2048, sha256: null }, { id: 'f2', name: 'n', contentType: null, size: 3, sha256: null }],
    }));
    const rows = el().querySelectorAll('.files-table tbody tr');
    expect(rows.length).toBe(2);
    expect(rows[0].textContent).toContain('backup');
    expect(rows[0].querySelector<HTMLSelectElement>('.mode-pick')!.value).toBe('4755');
    expect(rows[1].querySelector<HTMLSelectElement>('.owner-pick')!.value).toBe('custom');
    expect(rows[1].querySelector<HTMLInputElement>('.custom-owner')!.value).toBe('alice');
    expect(rows[1].querySelector<HTMLSelectElement>('.mode-pick')!.value).toBe('0644');
    el().querySelector<HTMLButtonElement>('[aria-label="Remove backup from box"]')!.click();
    fixture.detectChanges();
    expect(el().querySelectorAll('.files-table tbody tr').length).toBe(1);
    expect(el().querySelector('.build-state')!.textContent).toContain('Not built yet: build it before players can start it');
  });

  it('shows the build state and the compose file it wrote', async () => {
    await open(machinesLab({ ready: true }), blueprint({ machines: [box], version: 2, builtVersion: 2, changedSinceBuild: false, ready: true,
      builtAt: new Date().toISOString(), buildLog: { box: ['Step 1/2', 'done'] }, compose: 'services:\n  box:\n    image: amaterasu-built/lab1-box:2\n' }));
    expect(el().querySelector('.build-state')!.textContent!.trim()).toMatch(/^Built version 2 · /);
    expect(el().querySelector('.compose-written pre')!.textContent).toContain('amaterasu-built/lab1-box:2');
    expect(el().querySelector('.build-log summary')!.textContent).toContain('Log of box');

    const setup = el().querySelector<HTMLTextAreaElement>('textarea.setup')!;
    setup.value = 'useradd -m alice';
    setup.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    expect(el().querySelector('.build-state')!.textContent!.trim()).toBe('Changed since the last build: build again before players can start it');
  });

  it('shows the log of a machine that failed to build', async () => {
    await open(machinesLab(), blueprint({ machines: [box] }));
    api.build.and.returnValue(of({ built: false, machine: 'box', server: 'dock-a', message: 'setup.sh exited with 1', log: ['+ exit 1'],
      blueprint: blueprint({ machines: [box] }) }));
    button('Build machines')!.click();
    await settle();
    expect(api.build).toHaveBeenCalledWith('lab1');
    expect(el().querySelector('.build-failed')!.textContent).toContain('box on dock-a: setup.sh exited with 1');
    expect(el().querySelector('.build-log pre')!.textContent).toBe('+ exit 1');
  });

  it('goes back to the lab it was built for, and is used there once built', async () => {
    await open(machinesLab(), blueprint({ machines: [box] }), 'r1');
    const back = el().querySelector<HTMLAnchorElement>('.back-link')!;
    expect(back.textContent!.trim()).toBe('Back to Winter Range');
    expect(back.getAttribute('href')).toBe('/build/labs/r1?step=environment');
    expect(button('Use for Winter Range')!.disabled).toBeTrue();

    await open(machinesLab({ ready: true }), blueprint({ machines: [box], builtVersion: 1, changedSinceBuild: false, ready: true }), 'r1');
    const router = TestBed.inject(Router);
    spyOn(router, 'navigate').and.resolveTo(true);
    const use = button('Use for Winter Range')!;
    expect(use.disabled).toBeFalse();
    use.click();
    await settle();
    expect(api.useForRoom).toHaveBeenCalledWith('r1', 'lab1', 'PER_PLAYER');
    expect(router.navigate).toHaveBeenCalledWith(['/build/labs', 'r1'], { queryParams: { step: 'environment' } });
  });
});
