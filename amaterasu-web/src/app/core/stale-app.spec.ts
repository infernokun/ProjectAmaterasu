import { isChunkLoadError, reloadOnce } from './stale-app';

describe('stale app reload', () => {
  function memory(): Pick<Storage, 'getItem' | 'setItem'> {
    const values = new Map<string, string>();
    return { getItem: key => values.get(key) ?? null, setItem: (key, value) => void values.set(key, value) };
  }

  it('recognises a lazy file that could not be loaded, in each browser', () => {
    expect(isChunkLoadError(new TypeError('Failed to fetch dynamically imported module: http://x/chunk-AB12.js'))).toBeTrue();
    expect(isChunkLoadError(new TypeError('error loading dynamically imported module: http://x/chunk-AB12.js'))).toBeTrue();
    expect(isChunkLoadError(new TypeError('Importing a module script failed.'))).toBeTrue();
    expect(isChunkLoadError(new Error('Http failure response for /api/labs: 500'))).toBeFalse();
    expect(isChunkLoadError(undefined)).toBeFalse();
  });

  it('reloads once, and not again within a minute', () => {
    const storage = memory();
    const went: string[] = [];
    const go = (url: string) => went.push(url);
    expect(reloadOnce('/labs/r1', storage, go, 1_000_000)).toBeTrue();
    expect(reloadOnce('/labs/r1', storage, go, 1_030_000)).toBeFalse();
    expect(went).toEqual(['/labs/r1']);
    expect(reloadOnce('/labs/r1', storage, go, 1_070_000)).toBeTrue();
    expect(went.length).toBe(2);
  });
});
