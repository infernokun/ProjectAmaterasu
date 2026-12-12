import { LabStatus } from '../../../enums/lab-status.enum';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { EnvironmentView } from '../data/play.models';
import { canJoin, environmentStatus, viewerMeta, viewerStatus, windingDown, withTrackerChange } from './environment-status';

describe('environmentStatus', () => {
  const tracker = (labStatus: LabStatus, extra: object = {}) => new LabTracker({ id: 't1', labStatus, ...extra });

  it('maps every stored status to one of five, like the API', () => {
    expect(environmentStatus(null)).toBe('NOT_RUNNING');
    expect(environmentStatus(tracker(LabStatus.STOPPED))).toBe('NOT_RUNNING');
    expect(environmentStatus(tracker(LabStatus.ACTIVE))).toBe('RUNNING');
    expect(environmentStatus(tracker(LabStatus.DEGRADED))).toBe('RUNNING');
    expect(environmentStatus(tracker(LabStatus.PAUSED))).toBe('PAUSED');
    expect(environmentStatus(tracker(LabStatus.FAILED))).toBe('FAILED');
  });

  it('shows Starting for a start in progress anywhere, or a VM still booting', () => {
    expect(environmentStatus(tracker(LabStatus.STOPPED, { pendingAction: 'STARTING' }))).toBe('STARTING');
    expect(environmentStatus(tracker(LabStatus.PAUSED), 'RESUMING')).toBe('STARTING');
    expect(environmentStatus(tracker(LabStatus.ACTIVE, { pendingAction: 'STOPPING' }))).toBe('RUNNING');
    expect(environmentStatus(tracker(LabStatus.ACTIVE, { vms: [{ vmid: 1, status: 'running', guestAgent: true, ready: false }] })))
      .toBe('STARTING');
  });
});

describe('withTrackerChange', () => {
  const shared: EnvironmentView = {
    labId: 'def1', labName: 'Hunt', labType: 'VIRTUAL_MACHINE', mode: 'SHARED', status: 'NOT_RUNNING', trackerId: null,
    tracker: null, canControl: false, note: null, copiesRunning: 0, joined: true,
  };

  it("shows a player no copy before they join, even when it is pushed to them", () => {
    const copy = new LabTracker({ id: 't9', labStatus: LabStatus.ACTIVE, labStarted: { id: 'def1' }, roomId: 'lab1' });
    const outside: EnvironmentView = { ...shared, joined: false, labState: 'RUNNING' };
    expect(withTrackerChange(outside, 'lab1', copy, false, null)).toBe(outside);
    expect(withTrackerChange({ ...outside, canControl: true }, 'lab1', copy, false, null).trackerId).toBe('t9');
  });

  it('picks up a new shared copy for this lab only', () => {
    const copy = new LabTracker({ id: 't9', labStatus: LabStatus.ACTIVE, labStarted: { id: 'def1' }, roomId: 'lab1' });
    expect(withTrackerChange(shared, 'other', copy, false, null)).toBe(shared);
    const changed = withTrackerChange(shared, 'lab1', copy, false, null);
    expect(changed.trackerId).toBe('t9');
    expect(changed.status).toBe('RUNNING');
    expect(withTrackerChange(changed, 'lab1', copy, true, null).trackerId).toBeNull();
  });

  it("follows the viewer's team copy, not another team's", () => {
    const perTeam: EnvironmentView = { ...shared, mode: 'PER_TEAM' };
    const theirs = new LabTracker({ id: 't2', labStatus: LabStatus.ACTIVE, labStarted: { id: 'def1' }, labOwner: { id: 'blue' } });
    expect(withTrackerChange(perTeam, 'lab1', theirs, false, 'red')).toBe(perTeam);
    expect(withTrackerChange(perTeam, 'lab1', theirs, false, 'blue').trackerId).toBe('t2');
  });

  it('follows their own copy for a viewer without a team, in either owned-copy mode', () => {
    const solo = new LabTracker({ id: 't3', labStatus: LabStatus.ACTIVE, labStarted: { id: 'def1' }, solo: true });
    const mine = new LabTracker({ id: 't5', labStatus: LabStatus.ACTIVE, labStarted: { id: 'def1' }, ownerUserId: 'u1' });
    for (const mode of ['PER_TEAM', 'PER_PLAYER'] as const) {
      const view: EnvironmentView = { ...shared, mode };
      expect(withTrackerChange(view, 'lab1', solo, false, null, 'u1')).toBe(view);
      expect(withTrackerChange(view, 'lab1', mine, false, 'red', 'u1')).toBe(view);
      expect(withTrackerChange(view, 'lab1', mine, false, null, 'u1').trackerId).toBe('t5');
    }
  });

  it("follows the team's copy for a player on a team in a per-player lab", () => {
    const view: EnvironmentView = { ...shared, mode: 'PER_PLAYER' };
    const red = new LabTracker({ id: 't6', labStatus: LabStatus.ACTIVE, labStarted: { id: 'def1' }, labOwner: { id: 'red' } });
    expect(withTrackerChange(view, 'lab1', red, false, 'red', 'u1').trackerId).toBe('t6');
  });

  it("updates the matching copy in the list for those who run the lab", () => {
    const perTeam: EnvironmentView = {
      ...shared, mode: 'PER_TEAM', canControl: true, copies: [
        { target: 'team:red', label: 'Red', teamId: 'red', solo: false, members: 2, status: 'NOT_RUNNING', trackerId: null, tracker: null },
        { target: 'solo', label: 'Solo copy', teamId: null, solo: true, members: 1, status: 'NOT_RUNNING', trackerId: null, tracker: null },
      ],
    };
    const red = new LabTracker({ id: 't4', labStatus: LabStatus.ACTIVE, labStarted: { id: 'def1' }, labOwner: { id: 'red' } });
    const changed = withTrackerChange(perTeam, 'lab1', red, false, null);
    expect(changed.copies![0].status).toBe('RUNNING');
    expect(changed.copies![1].trackerId).toBeNull();
    expect(changed.trackerId).toBeNull();
  });
});

describe('viewerStatus', () => {
  const view = (extra: Partial<EnvironmentView>): EnvironmentView => ({
    labId: 'def1', labName: 'Hunt', labType: 'VIRTUAL_MACHINE', mode: 'PER_PLAYER', status: 'NOT_RUNNING', trackerId: null,
    tracker: null, canControl: false, note: null, copiesRunning: 0, joined: false, labState: 'RUNNING', ...extra,
  });

  it("shows a player who has not joined whether the lab runs", () => {
    expect(viewerStatus(view({}))).toBe('RUNNING');
    expect(canJoin(view({}))).toBeTrue();
    expect(viewerStatus(view({ labState: 'PAUSED' }))).toBe('PAUSED');
    expect(viewerStatus(view({ labState: 'STOPPED' }))).toBe('NOT_RUNNING');
  });

  it('reads a lab-wide pause or stop from a player copy still up, and never for staff', () => {
    const copy = (labStatus: LabStatus) => ({ id: 'p1', labStatus, labStarted: { id: 'def1' } });
    expect(windingDown(view({ joined: true, labState: 'PAUSED', tracker: copy(LabStatus.ACTIVE) }))).toBe('pause');
    expect(viewerMeta(view({ joined: true, labState: 'PAUSED', tracker: copy(LabStatus.ACTIVE) })).label).toBe('Pausing');
    expect(windingDown(view({ joined: true, labState: 'PAUSED', tracker: copy(LabStatus.PAUSED) }))).toBeNull();
    expect(windingDown(view({ joined: true, labState: 'STOPPED', tracker: copy(LabStatus.PAUSED) }))).toBe('stop');
    expect(windingDown(view({ joined: true, labState: 'STOPPED', tracker: copy(LabStatus.STOPPED) }))).toBeNull();
    expect(windingDown(view({ joined: true, labState: 'RUNNING', tracker: copy(LabStatus.ACTIVE) }))).toBeNull();
    expect(windingDown(view({ canControl: true, labState: 'PAUSED', tracker: copy(LabStatus.ACTIVE) }))).toBeNull();
    expect(viewerMeta(view({ joined: true, labState: 'STOPPED', tracker: copy(LabStatus.STOPPED) })).label).toBe('Not running');
  });

  it('shows the copy itself once joined, and to those who run the lab', () => {
    expect(viewerStatus(view({ joined: true }))).toBe('NOT_RUNNING');
    expect(canJoin(view({ joined: true }))).toBeFalse();
    expect(viewerStatus(view({ canControl: true }))).toBe('NOT_RUNNING');
    expect(canJoin(view({ canControl: true }))).toBeFalse();
  });
});
