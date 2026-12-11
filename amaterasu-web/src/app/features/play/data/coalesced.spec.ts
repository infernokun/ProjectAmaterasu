import { coalesced } from './coalesced';

describe('coalesced', () => {
  it('runs once at a time and folds calls made meanwhile into one more run', async () => {
    const releases: (() => void)[] = [];
    let runs = 0;
    const reload = coalesced(() => {
      runs++;
      return new Promise<void>(resolve => releases.push(resolve));
    });

    const first = reload();
    const second = reload();
    const third = reload();
    expect(runs).toBe(1);
    expect(second).toBe(third);

    releases[0]();
    await first;
    await Promise.resolve();
    expect(runs).toBe(2);
    releases[1]();
    await second;
    expect(runs).toBe(2);

    const later = reload();
    expect(runs).toBe(3);
    releases[2]();
    await later;
  });

  it('still runs the queued call when the one before it failed', async () => {
    let runs = 0;
    let fail: (error: Error) => void = () => undefined;
    const reload = coalesced(() => {
      runs++;
      return runs === 1 ? new Promise<void>((_, reject) => (fail = reject)) : Promise.resolve();
    });
    const first = reload().catch(() => 'failed');
    const second = reload();
    fail(new Error('down'));
    expect(await first).toBe('failed');
    await second;
    expect(runs).toBe(2);
  });
});
