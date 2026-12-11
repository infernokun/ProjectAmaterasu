/**
 * Wraps a reload so overlapping calls share runs: one runs at a time, and calls made while it runs share one
 * more run after it. Each call's promise settles after a run that started after the call, so replies never
 * land out of order and a burst of calls costs at most two requests.
 */
export function coalesced(run: () => Promise<void>): () => Promise<void> {
  let current: Promise<void> | null = null;
  let next: Promise<void> | null = null;
  const start = (): Promise<void> => {
    current = run().finally(() => (current = null));
    return current;
  };
  return () => {
    if (!current) return start();
    next ??= current.then(() => undefined, () => undefined).then(() => {
      next = null;
      return start();
    });
    return next;
  };
}
