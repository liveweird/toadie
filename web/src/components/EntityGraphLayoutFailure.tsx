import GraphLayoutGate from "./GraphLayoutGate";

/** A failed layout. Even the TREE alone failing ("Show everything" above the gate) would fail
 *  identically on a retry, so that case says the graph is too large and offers the way back. */
export default function EntityGraphLayoutFailure({
  timedOut,
  treeOnly,
  onRetry,
  onShowTopLevel,
  fallbackLabel,
}: {
  timedOut: boolean;
  treeOnly: boolean;
  onRetry: () => void;
  onShowTopLevel: () => void;
  fallbackLabel?: string;
}) {
  return !timedOut && treeOnly ? (
    <GraphLayoutGate kind="tooLarge" onShowTopLevel={onShowTopLevel} fallbackLabel={fallbackLabel} />
  ) : (
    <GraphLayoutGate kind="failed" timedOut={timedOut} onRetry={onRetry} />
  );
}
