import { memo } from "react";
import { ViewportPortal, useViewportStore } from "@xyflow/react";
import { framesInView, type ClusterFrame } from "../utils/graphLayout";
import classes from "../theme.module.css";

/**
 * The regions drawn behind the nodes, one per cluster (a namespace on the Graph page, a
 * selected hierarchy root tree on the Entity graph page — renamed from `NamespaceFrames.tsx`
 * once the shaping in `utils/graphLayout.ts` generalized to `clusterFrames`).
 *
 * They live in React Flow's VIEWPORT PORTAL rather than being nodes themselves — a frame is
 * decoration, not an entity: it must not be selectable, draggable, hit-testable, or counted
 * anywhere nodes are counted. The portal already sits inside the transformed viewport, so the
 * frames pan and zoom with the canvas for free, and `z-index: -1` puts them behind the nodes
 * and edges (the portal div is rendered last but carries no stacking context of its own).
 *
 * Making them React Flow PARENT nodes would have been the other route, and is the one to
 * avoid: a parent turns its members' positions parent-RELATIVE, which would silently
 * reinterpret every absolute position already stored in the per-user layout document.
 */
export default function ClusterFrames({
  frames,
  variant = "namespace",
  cull = false,
}: {
  frames: ClusterFrame[];
  variant?: "namespace" | "hierarchy";
  /** Mount only the frames in view, as `onlyRenderVisibleElements` does for the nodes (2.86.0:
   *  the large canvas has frames by the thousand). */
  cull?: boolean;
}) {
  if (frames.length === 0) return null;
  return cull ? <FramesInView frames={frames} variant={variant} /> : <Frames frames={frames} variant={variant} />;
}

/** The viewport-culled frames: re-filtered whenever the viewport or the canvas size changes. */
function FramesInView({ frames, variant }: { frames: ClusterFrame[]; variant: "namespace" | "hierarchy" }) {
  const transform = useViewportStore((state) => state.transform);
  const width = useViewportStore((state) => state.width);
  const height = useViewportStore((state) => state.height);
  return <Frames frames={framesInView(frames, transform, width, height)} variant={variant} />;
}

function Frames({ frames, variant }: { frames: ClusterFrame[]; variant: "namespace" | "hierarchy" }) {
  return (
    <ViewportPortal>
      {frames.map((frame) => (
        <FrameBox key={frame.key} frame={frame} variant={variant} />
      ))}
    </ViewportPortal>
  );
}

/** One frame. Memoised: a pan re-filters the culled list on every viewport change, but the frame
 *  objects themselves only change with the layout, so the frames that stay in view do not re-render. */
const FrameBox = memo(function FrameBox({ frame, variant }: { frame: ClusterFrame; variant: "namespace" | "hierarchy" }) {
  return (
    <div
      className={variant === "hierarchy" ? classes.hierarchyFrame : classes.namespaceFrame}
      data-depth={frame.depth}
      style={{
        position: "absolute",
        transform: `translate(${frame.x}px, ${frame.y}px)`,
        width: frame.width,
        height: frame.height,
        zIndex: -1,
      }}
    >
      <span
        className={variant === "hierarchy" ? classes.hierarchyFrameLabel : classes.namespaceFrameLabel}
        title={frame.label}
      >
        {frame.label}
      </span>
    </div>
  );
});
