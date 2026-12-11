import { Component, signal } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { Subject, of } from 'rxjs';
import { ServerType } from '../../../enums/server-type.enum';
import { SERVER, container } from '../../resources/resources.fixtures';
import { ServerResources } from '../../resources/resources.models';
import { ServerResourcesComponent } from './server-resources.component';
import { Server, ServersService } from './servers.service';

const NODE: Server = { id: 's1', name: 'pve-a', ipAddress: '10.0.0.5', port: null, serverType: ServerType.PROXMOX, dockerConnection: null,
  noNewLabs: false, stats: null };

@Component({
  imports: [ServerResourcesComponent],
  template: `<app-server-resources [server]="server()" />`,
})
class HostComponent {
  readonly server = signal(NODE);
}

describe('ServerResourcesComponent', () => {
  let fixture: ComponentFixture<HostComponent>;
  let api: jasmine.SpyObj<ServersService>;

  async function render(view: ServerResources = SERVER) {
    api = jasmine.createSpyObj<ServersService>('ServersService', ['resources']);
    api.resources.and.returnValue(of(view));
    TestBed.configureTestingModule({ imports: [HostComponent], providers: [{ provide: ServersService, useValue: api }] });
    fixture = TestBed.createComponent(HostComponent);
    fixture.detectChanges();
    await new Promise(resolve => setTimeout(resolve, 10));
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;
  const text = (node: Element | null) => node!.textContent!.replace(/\s+/g, ' ').trim();
  const sections = () => el().querySelectorAll<HTMLDetailsElement>('details.sec');

  it('puts what the labs use next to the host totals', async () => {
    await render();
    expect(api.resources).toHaveBeenCalledWith('s1');
    const strip = text(el().querySelector('.strip'));
    expect(strip).toContain('1 lab · 1 copy · 1 VM');
    expect(strip).toContain('1 / 16 cores');
    expect(strip).toContain('1 GB / 64 GB');
  });

  it('folds labs to copies and copies to their VMs', async () => {
    await render();
    const [labs, others] = Array.from(sections());
    expect(labs.open).toBeTrue();
    expect(text(labs.querySelector('summary'))).toBe('Labs on this server1');
    expect(text(labs.querySelector('summary .nav-count'))).toBe('1');
    const lab = labs.querySelector<HTMLDetailsElement>('details.lab')!;
    expect(lab.open).toBeFalse();
    expect(text(lab.querySelector('summary'))).toContain('Hunt');
    expect(text(lab.querySelector('summary'))).toContain('1 copy · 1 VM');
    lab.querySelector('summary')!.click();
    const row = lab.querySelector<HTMLDetailsElement>('app-copy-row details')!;
    expect(row.open).toBeFalse();
    expect(text(row.querySelector('summary'))).toContain('Shared copy · Winter Range');
    row.querySelector('summary')!.click();
    expect(text(row.querySelector('table'))).toContain('bastion');

    expect(others.open).toBeFalse();
    expect(text(others.querySelector('summary .nav-count'))).toBe('1');
    expect(text(others.querySelector('summary'))).toContain('1 template');
    expect(text(others.querySelector('table'))).toContain('someones-vm');
    const templates = others.querySelector('details.tpl')!;
    expect(text(templates.querySelector('table'))).toContain('tpl-bastion');
    expect(text(templates.querySelector('table'))).toContain('Template');
  });

  it('lists containers no copy owns with their project, and says when the agent is too old to', async () => {
    await render({ ...SERVER, serverType: 'DOCKER_HOST', otherVms: [], templates: [],
      otherContainers: [container({ id: 'g1', name: 'grafana', project: 'monitoring', tracker: null, managed: false })] });
    expect(text(sections()[1].querySelector('table'))).toContain('grafana monitoring');

    TestBed.resetTestingModule();
    await render({ ...SERVER, serverType: 'DOCKER_HOST', othersListed: false, otherVms: [], templates: [],
      reach: { ...SERVER.reach, usage: false, note: 'Usage needs agent 0.2.0+' } });
    expect(text(sections()[1].querySelector('summary .nav-count'))).toBe('?');
    expect(text(sections()[1])).toContain('Listing them needs agent 0.2.0+.');
    expect(text(el().querySelector('.reach'))).toBe('Usage needs agent 0.2.0+');
  });

  it('keeps its data and open sections when the page reloads the same server', async () => {
    await render();
    const lab = () => sections()[0].querySelector<HTMLDetailsElement>('details.lab')!;
    lab().querySelector('summary')!.click();
    expect(lab().open).toBeTrue();
    fixture.componentInstance.server.set({ ...NODE, stats: null });
    fixture.detectChanges();
    await new Promise(resolve => setTimeout(resolve, 10));
    fixture.detectChanges();
    expect(api.resources).toHaveBeenCalledTimes(1);
    expect(el().querySelector('app-skeleton')).toBeNull();
    expect(lab().open).toBeTrue();
  });

  it('reads another server when one is picked, and shows the last answer at once when coming back', async () => {
    await render();
    fixture.componentInstance.server.set({ ...NODE, id: 's2', name: 'pve-b' });
    fixture.detectChanges();
    await new Promise(resolve => setTimeout(resolve, 10));
    expect(api.resources.calls.allArgs()).toEqual([['s1'], ['s2']]);
    api.resources.and.returnValue(new Subject<ServerResources>());
    fixture.componentInstance.server.set(NODE);
    fixture.detectChanges();
    expect(el().querySelector('app-skeleton')).toBeNull();
    expect(text(el().querySelector('.strip'))).toContain('1 lab');
  });
});
