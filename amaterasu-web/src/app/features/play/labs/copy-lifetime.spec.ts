import { LabStatus } from '../../../enums/lab-status.enum';
import { LabTracker } from '../../../models/lab/lab-tracker.model';
import { LifetimeWarnings, canExtend, copyLifetime, lifetimeLabel, minutes, nextPause } from './copy-lifetime';

const NOW = Date.parse('2026-12-08T12:00:00Z');
const MIN = 60_000;
const iso = (ms: number) => new Date(ms).toISOString();

function copy(patch: object = {}, lab: object = {}): LabTracker {
  return new LabTracker({
    id: 't1', labStatus: LabStatus.ACTIVE, extensionsUsed: 0, expiresAt: iso(NOW + 42 * MIN), lastActivityAt: iso(NOW),
    labStarted: { id: 'def1', name: 'Hunt', copyLifetimeMinutes: 60, idlePauseMinutes: null, extendMinutes: 15, maxExtensions: 2, ...lab },
    ...patch,
  });
}

describe('copy lifetime', () => {
  it('counts down to the lifetime pause', () => {
    const life = copyLifetime(copy())!;
    expect(lifetimeLabel(life, NOW)).toBe('Pauses in 42 m');
    expect(lifetimeLabel(life, NOW + 41.5 * MIN)).toBe('Pauses in 1 m');
    expect(lifetimeLabel(copyLifetime(copy({ expiresAt: iso(NOW + 75 * MIN) }))!, NOW)).toBe('Pauses in 1 h 15 m');
    expect(canExtend(life)).toBeTrue();
  });

  it("uses the API's idle pause, which covers a player's own copy without one of its own", () => {
    const life = copyLifetime(copy({ expiresAt: null, ownerUserId: 'u1', idlePauseMinutes: 30 }, { copyLifetimeMinutes: null }))!;
    expect(lifetimeLabel(life, NOW)).toBe('Pauses after 30 m idle');
  });

  it('says how long idle copies last when only that limit is set', () => {
    const life = copyLifetime(copy({ expiresAt: null }, { copyLifetimeMinutes: null, idlePauseMinutes: 30 }))!;
    expect(lifetimeLabel(life, NOW)).toBe('Pauses after 30 m idle');
    expect(nextPause(life)).toEqual({ at: NOW + 30 * MIN, kind: 'idle' });
    expect(canExtend(life)).toBeFalse();
  });

  it('picks whichever pause comes first', () => {
    const life = copyLifetime(copy({}, { idlePauseMinutes: 10 }))!;
    expect(nextPause(life)?.kind).toBe('idle');
    expect(nextPause(copyLifetime(copy({}, { idlePauseMinutes: 90 }))!)?.kind).toBe('lifetime');
  });

  it('has nothing to say for copies that are not running or have no limits', () => {
    expect(copyLifetime(copy({ labStatus: LabStatus.PAUSED }))).toBeNull();
    expect(copyLifetime(copy({ expiresAt: null }, { copyLifetimeMinutes: null }))).toBeNull();
    expect(copyLifetime(null)).toBeNull();
  });

  it('stops offering Extend once the run used them all', () => {
    expect(canExtend(copyLifetime(copy({ extensionsUsed: 2 }))!)).toBeFalse();
    expect(canExtend(copyLifetime(copy({}, { maxExtensions: null }))!)).toBeFalse();
  });

  it('reads minutes like a clock', () => {
    expect(minutes(0)).toBe('1 m');
    expect(minutes(60)).toBe('1 h');
    expect(minutes(125)).toBe('2 h 5 m');
  });
});

describe('LifetimeWarnings', () => {
  it('warns once about five minutes before the pause, offering Extend when there is one', () => {
    const warnings = new LifetimeWarnings();
    const soon = copy({ expiresAt: iso(NOW + 4 * MIN) });
    expect(warnings.check(copy(), NOW)).toEqual([]);
    expect(warnings.check(soon, NOW)).toEqual(['Hunt pauses in 4 m. Extend it to keep working.']);
    expect(warnings.check(soon, NOW + 30_000)).toEqual([]);
    // Extended, then close again: a new deadline gets its own warning
    expect(warnings.check(copy({ expiresAt: iso(NOW + 3 * MIN), extensionsUsed: 2 }), NOW)).toEqual(['Hunt pauses in 3 m. Progress is kept.']);
  });

  it('warns about an idle pause and tells when the copy was paused', () => {
    const warnings = new LifetimeWarnings();
    const idle = copy({ expiresAt: null, lastActivityAt: iso(NOW - 27 * MIN) }, { copyLifetimeMinutes: null, idlePauseMinutes: 30 });
    expect(warnings.check(idle, NOW)).toEqual(['Hunt pauses in 3 m unless someone works in it.']);
    const paused = copy({ labStatus: LabStatus.PAUSED, autoPauseReason: 'Paused after 30 m idle' });
    expect(warnings.check(paused, NOW + 4 * MIN)).toEqual(['Hunt: Paused after 30 m idle. Progress is kept.']);
    expect(warnings.check(paused, NOW + 5 * MIN)).toEqual([]);
  });

  it('says nothing about a copy found already paused', () => {
    const warnings = new LifetimeWarnings();
    expect(warnings.check(copy({ labStatus: LabStatus.PAUSED, autoPauseReason: 'Paused after 1 h' }), NOW)).toEqual([]);
  });
});
