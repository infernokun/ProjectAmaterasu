import { clockOffset, labClock, shortDuration } from './lab-clock';

describe('lab clock', () => {
  const now = Date.parse('2026-11-05T10:00:00Z');
  const at = (minutes: number) => new Date(now + minutes * 60_000).toISOString();

  it('writes durations compactly', () => {
    expect(shortDuration(40_000)).toBe('40 s');
    expect(shortDuration(35 * 60_000)).toBe('35 m');
    expect(shortDuration((2 * 60 + 14) * 60_000)).toBe('2 h 14 m');
    expect(shortDuration(3 * 3_600_000)).toBe('3 h');
    expect(shortDuration((26 * 60) * 60_000)).toBe('1 d 2 h');
  });

  it('counts down to the opening, then to the close, then says closed', () => {
    const room = { opensAt: at(35), closesAt: at(120) };
    expect(labClock(room, now)).toEqual({ phase: 'UPCOMING', label: 'Opens in 35 m', tone: 'accent' });
    expect(labClock(room, now + 36 * 60_000)).toEqual({ phase: 'OPEN', label: '1 h 24 m left', tone: 'active' });
    expect(labClock(room, now + 115 * 60_000).tone).toBe('warn');
    expect(labClock(room, now + 120 * 60_000)).toEqual({ phase: 'CLOSED', label: 'Closed', tone: 'off' });
  });

  it('shows nothing for a lab without a clock', () => {
    expect(labClock({ opensAt: null, closesAt: null }, now).label).toBe('');
    expect(labClock(null, now).phase).toBe('OPEN');
  });

  it('corrects for a viewer clock that runs behind the server', () => {
    expect(clockOffset('2026-11-05T10:00:05Z', now)).toBe(5000);
    expect(clockOffset(null, now)).toBe(0);
  });
});
