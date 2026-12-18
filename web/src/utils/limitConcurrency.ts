/** Runs `task` when a slot is free; a task whose `signal` aborts while it waits leaves the queue and is never started. */
export type RunLimited = <T>(task: () => Promise<T>, signal?: AbortSignal) => Promise<T>;

/**
 * A limiter that lets at most `max` tasks run at once, in arrival order. For a page whose rows each ask the server something: the
 * browser holds only a few connections per host, and a page of slow answers must not hold them all.
 */
export function createLimiter(max: number): RunLimited {
  let active = 0;
  const waiting: Array<() => void> = [];
  return async (task, signal) => {
    signal?.throwIfAborted();
    if (active < max) {
      active += 1;
    } else {
      // The finishing task hands its slot over, so `active` does not change here.
      await new Promise<void>((resolve, reject) => {
        const onAbort = () => {
          waiting.splice(waiting.indexOf(start), 1);
          reject(signal?.reason);
        };
        const start = () => {
          signal?.removeEventListener("abort", onAbort);
          resolve();
        };
        signal?.addEventListener("abort", onAbort, { once: true });
        waiting.push(start);
      });
    }
    try {
      return await task();
    } finally {
      const next = waiting.shift();
      if (next) next();
      else active -= 1;
    }
  };
}
