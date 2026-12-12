import { ComponentFixture, TestBed } from '@angular/core/testing';
import { MatDialog } from '@angular/material/dialog';
import { of, throwError } from 'rxjs';
import { ToastService } from '../../../../shared/services/toast.service';
import { LAB } from '../../../resources/resources.fixtures';
import { LabResources } from '../../../resources/resources.models';
import { CopyRebuild } from '../copy-rebuild';
import { LabManageApi } from './lab-manage-api.service';
import { ManageActions } from './manage-actions.service';
import { ManageResourcesComponent } from './manage-resources.component';

describe('ManageResourcesComponent', () => {
  let fixture: ComponentFixture<ManageResourcesComponent>;
  let api: jasmine.SpyObj<LabManageApi>;

  async function render(view: LabResources | Error = LAB) {
    api = jasmine.createSpyObj<LabManageApi>('LabManageApi', ['resources']);
    api.resources.and.returnValue(view instanceof Error ? throwError(() => view) : of(view));
    TestBed.configureTestingModule({
      imports: [ManageResourcesComponent],
      providers: [
        ManageActions,
        { provide: LabManageApi, useValue: api },
        { provide: MatDialog, useValue: jasmine.createSpyObj('MatDialog', ['open']) },
        { provide: CopyRebuild, useValue: {} },
        { provide: ToastService, useValue: jasmine.createSpyObj('ToastService', ['success', 'show', 'error']) },
      ],
    });
    const actions = TestBed.inject(ManageActions);
    actions.labId.set('r1');
    actions.tab.set('resources');
    fixture = TestBed.createComponent(ManageResourcesComponent);
    fixture.detectChanges();
    await new Promise(resolve => setTimeout(resolve, 10));
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const text = (node: Element | null) => node!.textContent!.replace(/\s+/g, ' ').trim();

  it('sums the lab up and lists one collapsed row per copy', async () => {
    await render();
    expect(api.resources).toHaveBeenCalledWith('r1');
    const strip = text(el().querySelector('.strip'));
    expect(strip).toContain('2 running · 1 paused');
    expect(strip).toContain('1 VM · 3 containers');
    expect(strip).toContain('1.25 / 4 cores');
    expect(strip).toContain('1.1 GB / 3 GB');
    expect(strip).toContain('updated 0 s ago');
    const rows = el().querySelectorAll('app-copy-row details');
    expect(rows.length).toBe(3);
    rows.forEach(row => expect((row as HTMLDetailsElement).open).toBeFalse());
    expect(text(rows[0].querySelector('summary'))).toContain('Night Owls');
    expect(text(rows[0].querySelector('summary'))).toContain('dock-1');
    expect(text(rows[0].querySelector('summary'))).toContain('1 container');
    expect(text(rows[0].querySelector('summary'))).toContain('64 MB / 512 MB');
  });

  it('says what one copy needs and about how many more fit', async () => {
    await render({ ...LAB, capacity: { memoryGb: 1.5, cpuCores: 2, declared: true, moreCopies: 4 } });
    const strip = text(el().querySelector('.strip'));
    expect(strip).toContain('About 4 more copies fit');
    expect(strip).toContain('Each copy: 1.5 GB, 2 cores');
  });

  it('leaves the estimate out when it cannot be told', async () => {
    await render({ ...LAB, capacity: { memoryGb: 2.25, cpuCores: null, declared: false, moreCopies: null } });
    const strip = text(el().querySelector('.strip'));
    expect(strip).not.toContain('more cop');
    expect(strip).toContain('Each copy: 2.3 GB');
  });

  it('opening a copy shows its containers, and a mixed copy its VMs too', async () => {
    await render();
    const rows = el().querySelectorAll<HTMLDetailsElement>('app-copy-row details');
    rows[0].querySelector('summary')!.click();
    fixture.detectChanges();
    expect(rows[0].open).toBeTrue();
    const table = rows[0].querySelector('table')!;
    expect(text(table)).toContain('web');
    expect(text(table)).toContain('healthy');
    expect(table.querySelector('th[scope=row]')!.getAttribute('title')).toContain('10.200.0.2');

    const mixed = rows[1];
    expect(text(mixed.querySelector('summary'))).toContain('pve-a + dock-1');
    expect(text(mixed.querySelector('summary'))).toContain('1 VM · 1 container');
    const tables = mixed.querySelectorAll('table');
    expect(tables.length).toBe(2);
    expect(text(tables[0])).toContain('bastion');
    expect(text(tables[0])).toContain('150');
    expect(text(tables[0])).toContain('2 h');
    expect(text(tables[1])).toContain('db');
  });

  it('a paused copy shows its state and no usage', async () => {
    await render();
    const paused = el().querySelectorAll('app-copy-row details')[2];
    const summary = text(paused.querySelector('summary'));
    expect(summary).toContain('Paused');
    expect(summary).toContain('— / 1 cores');
    expect(summary).toContain('— / 512 MB');
  });

  it('says when a server gives no usage', async () => {
    await render({ ...LAB, servers: [{ serverId: 's1', serverName: 'dock-1', serverType: 'DOCKER_HOST', reachable: true, usage: false,
      note: 'Usage needs agent 0.2.0+' }, { serverId: 's2', serverName: 'pve-b', serverType: 'PROXMOX', reachable: false, usage: false,
      note: 'pve-b did not answer within 10 s' }] });
    const notes = el().querySelectorAll('.reach');
    expect(text(notes[0])).toBe('dock-1: Usage needs agent 0.2.0+');
    expect(notes[1].classList).toContain('bad');
  });

  it('shows why it could not load', async () => {
    await render(new Error('down'));
    expect(text(el().querySelector('app-empty-state'))).toContain('Resources could not be loaded');
  });
});
