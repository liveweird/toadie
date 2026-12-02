/**
 * Optional lazy chunks: a chunk whose absence degrades a feature instead of breaking the page (the rule-instructions
 * Markdown renderer has a plain-text fallback). `main.tsx` answers a failed dynamic import (`vite:preloadError`, after a
 * redeploy removed the old hashed files) by reloading the page once; for an optional chunk that reload would only throw
 * away the open dialog, so its caller wraps the import in `loadOptionalChunk` and the handler stands aside while one is in
 * flight. The import itself still rejects, and the caller's error boundary shows the fallback.
 */
let inFlight = 0;

export function loadOptionalChunk<T>(load: () => Promise<T>): Promise<T> {
  inFlight += 1;
  return load().finally(() => {
    inFlight -= 1;
  });
}

/** True while at least one optional chunk is loading: the global chunk-reload recovery must not run then. */
export function optionalChunkLoading(): boolean {
  return inFlight > 0;
}
