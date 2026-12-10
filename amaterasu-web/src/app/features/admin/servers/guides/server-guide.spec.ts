import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideRouter } from '@angular/router';
import { Clipboard } from '@angular/cdk/clipboard';
import { DockerGuideComponent } from './docker-guide.component';
import { ProxmoxGuideComponent, grantsIn } from './proxmox-guide.component';
import { ServerGuidePage } from './server-guide.page';
import { SetupFileComponent } from './setup-file.component';
import { DOCKER_FILES, PROXMOX_FILES, SETUP_BASE } from './setup-files';
import { HOST_OS } from './host-os';

const SCRIPT = `NODE=pve
pveum role add AmaterasuVMs --privs "VM.Audit VM.Clone"
pveum role add AmaterasuNode --privs "Sys.Audit"
pveum acl modify /vms --users "$APP_USER" --roles AmaterasuVMs
pveum acl modify "/nodes/$NODE" --users "$APP_USER" --roles AmaterasuNode
`;

function pickButton(fixture: ComponentFixture<unknown>, label: string): HTMLButtonElement {
  fixture.detectChanges();
  const button = [...(fixture.nativeElement as HTMLElement).querySelectorAll<HTMLButtonElement>('.seg button')]
    .find(b => b.textContent!.trim() === label);
  if (!button) throw new Error(`no button ${label}`);
  return button;
}

function setup(): HttpTestingController {
  TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([])] });
  return TestBed.inject(HttpTestingController);
}

describe('grantsIn', () => {
  it('reads each path with its role and privileges', () => {
    expect(grantsIn(SCRIPT)).toEqual([
      { path: '/vms', role: 'AmaterasuVMs', privileges: ['VM.Audit', 'VM.Clone'] },
      { path: '/nodes/<node>', role: 'AmaterasuNode', privileges: ['Sys.Audit'] },
    ]);
  });
});

describe('SetupFileComponent', () => {
  let http: HttpTestingController;
  let fixture: ComponentFixture<SetupFileComponent>;
  const el = () => fixture.nativeElement as HTMLElement;
  const copyButton = () => el().querySelector<HTMLButtonElement>('button')!;

  beforeEach(() => {
    http = setup();
    fixture = TestBed.createComponent(SetupFileComponent);
  });

  afterEach(() => http.verify());

  it('shows a served file with a download link', async () => {
    fixture.componentRef.setInput('path', 'docker/daemon.json');
    fixture.componentRef.setInput('installTo', '/etc/docker/daemon.json');
    fixture.detectChanges();
    http.expectOne(SETUP_BASE + 'docker/daemon.json').flush('{"live-restore": true}');
    await fixture.whenStable();
    fixture.detectChanges();
    expect(el().querySelector('pre')!.textContent).toBe('{"live-restore": true}');
    const link = el().querySelector('a')!;
    expect(link.getAttribute('href')).toBe('assets/server-setup/docker/daemon.json');
    expect(link.getAttribute('download')).toBe('daemon.json');
    expect(el().textContent).toContain('/etc/docker/daemon.json');
    expect(copyButton().getAttribute('aria-label')).toBe('Copy daemon.json');
  });

  it('copies and says so in a status message', async () => {
    const clipboard = TestBed.inject(Clipboard);
    const copy = spyOn(clipboard, 'copy').and.returnValue(true);
    fixture.componentRef.setInput('text', 'sudo cat /etc/amaterasu-agent/token');
    fixture.componentRef.setInput('label', 'Read the token');
    fixture.detectChanges();
    copyButton().click();
    fixture.detectChanges();
    expect(copy).toHaveBeenCalledWith('sudo cat /etc/amaterasu-agent/token');
    expect(el().querySelector('[role=status]')!.textContent).toBe('Copied');
    expect(el().querySelector('a')).toBeNull();

    copy.and.returnValue(false);
    copyButton().click();
    fixture.detectChanges();
    expect(el().querySelector('[role=status]')!.textContent).toBe('Copy failed');
    expect(copyButton().disabled).toBeFalse();
  });

  it('says when a file cannot be loaded', async () => {
    fixture.componentRef.setInput('path', 'docker/missing.sh');
    fixture.detectChanges();
    http.expectOne(SETUP_BASE + 'docker/missing.sh').flush('', { status: 404, statusText: 'Not Found' });
    await fixture.whenStable();
    fixture.detectChanges();
    expect(el().querySelector('[role=alert]')!.textContent).toContain('Could not load missing.sh');
  });
});

describe('The guides', () => {
  let http: HttpTestingController;

  beforeEach(() => (http = setup()));
  afterEach(() => localStorage.removeItem('amaterasu.guide.host-os'));

  it('show every Docker setup file across the systems, and nothing else', () => {
    const fixture = TestBed.createComponent(DockerGuideComponent);
    const shown = new Set<string>();
    for (const os of HOST_OS) {
      pickButton(fixture, os.label).click();
      fixture.detectChanges();
      http.match(() => true).forEach(r => shown.add(r.request.url.slice(SETUP_BASE.length)));
    }
    expect([...shown].sort()).toEqual(DOCKER_FILES.map(f => f.path).sort());
    const downloads = [...(fixture.nativeElement as HTMLElement).querySelectorAll('section a[download]')].map(a => a.getAttribute('href'));
    expect(downloads).toEqual(DOCKER_FILES.map(f => SETUP_BASE + f.path));
  });

  it('give the commands of the picked system and release', () => {
    const fixture = TestBed.createComponent(DockerGuideComponent);
    const el = fixture.nativeElement as HTMLElement;
    const text = () => el.textContent!;
    pickButton(fixture, 'Ubuntu / Kubuntu').click();
    fixture.detectChanges();
    expect(text()).toContain('--host-os ubuntu-26.04');
    expect(text()).toContain('nmcli connection add');
    expect(text()).toContain('sudo ufw allow in on enp1s0');

    pickButton(fixture, 'Fedora').click();
    fixture.detectChanges();
    pickButton(fixture, '44').click();
    fixture.detectChanges();
    expect(text()).toContain('--repofrompath=amaterasu,/opt/amaterasu-lab-server/packages/fedora-44');
    expect(text()).toContain('iptables-nft');
    expect(text()).toContain('firewall-cmd');
    expect(text()).not.toContain('ufw allow');

    pickButton(fixture, 'Alpine').click();
    fixture.detectChanges();
    expect(text()).toContain('packages/alpine-3.24');
    expect(text()).toContain('rc-update add docker default');
    expect(text()).toContain('iproute2');
    expect(text()).not.toContain('sudo ');
    expect(text()).not.toContain('systemctl');
    expect(pickButton(fixture, 'Alpine').getAttribute('aria-pressed')).toBe('true');
    http.match(() => true);
  });

  it('build the Proxmox privilege table from the served script', async () => {
    const fixture = TestBed.createComponent(ProxmoxGuideComponent);
    fixture.detectChanges();
    for (const req of http.match(SETUP_BASE + 'proxmox/create-user.sh')) {
      req.flush(SCRIPT);
    }
    await fixture.whenStable();
    fixture.detectChanges();
    const rows = [...(fixture.nativeElement as HTMLElement).querySelectorAll('tbody tr')]
      .map(r => [...r.querySelectorAll('td')].map(td => td.textContent!.trim()).join(' | '));
    expect(rows).toEqual(['/vms | AmaterasuVMs | VM.Audit VM.Clone', '/nodes/<node> | AmaterasuNode | Sys.Audit']);
  });

  it('switch with the route and mark the current tab', () => {
    const fixture = TestBed.createComponent(ServerGuidePage);
    fixture.componentRef.setInput('kind', 'proxmox');
    fixture.detectChanges();
    const el = fixture.nativeElement as HTMLElement;
    expect(el.querySelector('app-proxmox-guide')).not.toBeNull();
    expect(el.querySelector('app-docker-guide')).toBeNull();
    fixture.componentRef.setInput('kind', 'security-onion');
    fixture.detectChanges();
    expect(el.querySelector('app-security-onion-guide')).not.toBeNull();
    expect(el.textContent).toContain('sudo cat /etc/amaterasu-so-agent/token');
    expect(el.textContent).toContain('--listen 192.168.10.15 --allow 192.168.10.10');
    expect(el.textContent).toContain('lab push-dataset <lab>');
    fixture.componentRef.setInput('kind', 'anything');
    fixture.detectChanges();
    expect(el.querySelector('app-docker-guide')).not.toBeNull();
    expect([...el.querySelectorAll('nav a')].map(a => a.getAttribute('href')))
      .toEqual(['/admin/servers/guide/docker', '/admin/servers/guide/proxmox', '/admin/servers/guide/security-onion']);
  });
});

describe('The served setup files', () => {
  const read = async (path: string) => {
    const res = await fetch('/' + SETUP_BASE + path);
    expect(res.ok).withContext(path).toBeTrue();
    return res.text();
  };

  it('are all there', async () => {
    for (const file of [...DOCKER_FILES, ...PROXMOX_FILES]) {
      expect((await read(file.path)).length).withContext(file.path).toBeGreaterThan(0);
    }
  });

  it('run the agent as its API needs: host network, the Docker socket, its data path and config', async () => {
    const compose = await read('docker/compose.yml');
    for (const part of ['image: amaterasu-docker-agent:${AGENT_TAG', 'network_mode: host', 'pull_policy: never',
      '/var/run/docker.sock:/var/run/docker.sock', '/var/lib/amaterasu-agent:/var/lib/amaterasu-agent', '/etc/amaterasu-agent:/config',
      'AGENT_LISTEN:', 'AGENT_PLAYER_ADDRESS:', 'AGENT_BASTION_PORTS:']) {
      expect(compose).withContext(part).toContain(part);
    }
    const env = await read('docker/agent.env');
    for (const key of ['AGENT_TAG=', 'AGENT_LISTEN=', 'AGENT_PLAYER_ADDRESS=', 'AGENT_BASTION_PORTS=']) {
      expect(env).withContext(key).toContain(key);
    }
  });

  it('keep Docker off the event networks', async () => {
    const daemon = JSON.parse(await read('docker/daemon.json'));
    const base: string = daemon['default-address-pools'][0].base;
    expect(base.startsWith('192.168.')).toBeFalse();
    expect(daemon['live-restore']).toBeTrue();
    expect(daemon['log-opts']['max-size']).toBeTruthy();
  });
});
