import { EnvironmentFitView, ServerAvailability, capacityLine, fitCell, matrix } from './availability';

const fit = (labId: string, labName: string, patch: Partial<EnvironmentFitView> = {}): EnvironmentFitView => ({
  labId, labName, labType: 'VIRTUAL_MACHINE', published: true, fit: 'READY', templates: [], missing: [], note: null, ...patch,
});

const server = (serverId: string, environments: EnvironmentFitView[], patch: Partial<ServerAvailability> = {}): ServerAvailability => ({
  serverId, serverName: serverId, serverType: 'PROXMOX', online: true, noNewLabs: false, problem: null, environments, ...patch,
});

describe('availability', () => {
  const hunt = fit('l1', 'Linux Box Hunt', {
    templates: [{ vmid: 9003, name: 'tpl-bastion' }, { vmid: 9004, name: 'tpl-linux-hunt' }],
  });
  const git = fit('l2', 'Git Archaeology', {
    fit: 'MISSING_TEMPLATES', templates: [{ vmid: 9003, name: 'tpl-bastion' }], missing: [9006], note: 'Missing template 9006',
  });
  const compose = fit('l3', 'Web shop', { labType: 'DOCKER_COMPOSE', fit: 'WRONG_TYPE', note: 'Compose environments run on Docker hosts' });

  it('labels each fit with its colour and reason', () => {
    const pve = server('proxmox2', [hunt, git, compose]);
    expect(fitCell(hunt, pve)).toEqual({ tone: 'active', label: 'Ready', detail: 'Has tpl-bastion (9003), tpl-linux-hunt (9004)' });
    expect(fitCell(git, pve).label).toBe('Missing 9006');
    expect(fitCell(git, pve).detail).toBe('proxmox2 has no template 9006; it has tpl-bastion (9003)');
    expect(fitCell(hunt, { ...pve, noNewLabs: true }).label).toBe('No new labs');
    expect(fitCell(fit('l1', 'x', { fit: 'OFFLINE' }), pve).tone).toBe('off');
    expect(fitCell(fit('l1', 'x', { fit: 'UNKNOWN', note: 'Templates could not be read: 401' }), pve).detail).toContain('401');
    expect(fitCell(compose, pve).label).toBe('—');
  });

  it('names the images a Docker host lacks', () => {
    const docker = server('lab-1', [], { serverType: 'DOCKER_HOST' });
    const shop = fit('l3', 'Web shop', { labType: 'DOCKER_COMPOSE', fit: 'MISSING_IMAGES', images: ['nginx:1.27'], missingImages: ['postgres:17'] });
    expect(fitCell(shop, docker).label).toBe('Missing postgres:17');
    expect(fitCell(shop, docker).detail).toBe('lab-1 does not have postgres:17. Hosts never pull; load it on the host. It has nginx:1.27');
    expect(fitCell({ ...shop, missingImages: ['a:1', 'b:2'] }, docker).label).toBe('Missing 2 images');
    expect(fitCell({ ...shop, fit: 'READY', missingImages: [] }, docker).detail).toBe('Has nginx:1.27');
    expect(fitCell({ ...shop, fit: 'UNKNOWN', note: null }, docker).detail).toBe("lab-1's images could not be read");
  });

  it('counts what a server can start, only among environments of its kind', () => {
    expect(capacityLine(server('proxmox2', [hunt, git, compose]))).toBe('Can start 1 of 2 environments');
    expect(capacityLine(server('proxmox2', [hunt, git], { online: false }))).toBe("Offline · 2 environments can't be checked");
    expect(capacityLine(server('docker-01', [{ ...hunt, fit: 'WRONG_TYPE' }]))).toBe('No environments of this kind yet');
  });

  it('builds the grid with environments down the side and servers across', () => {
    const rows = matrix([
      server('proxmox-mock', [hunt, { ...git, fit: 'READY', missing: [] }, compose]),
      server('proxmox2', [hunt, git, compose], { online: false }),
    ]);
    expect(rows.map(row => row.labName)).toEqual(['Git Archaeology', 'Linux Box Hunt']);
    expect(rows[0].cells.map(c => [c.serverId, c.cell.label])).toEqual([['proxmox-mock', 'Ready'], ['proxmox2', 'Missing 9006']]);
  });
});
