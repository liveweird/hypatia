import { ViewportPortal } from "@xyflow/react";
import type { GraphFrame } from "../utils/catalogGraph";

const BORDER = "light-dark(var(--mantine-color-gray-5), var(--mantine-color-dark-2))";

const LINE: Record<GraphFrame["kind"], string> = {
  database: `2px solid ${BORDER}`,
  schema: `1px dashed ${BORDER}`,
  table: `1px solid ${BORDER}`,
};

/**
 * The labelled boundaries behind the nodes. They live in React Flow's viewport portal, so they pan and
 * zoom with the canvas and are neither selectable nor draggable. The line tells them apart as well as the label:
 * heavy for a database, dashed for a schema, thin for a table around its columns.
 */
export default function GraphFrames({ frames }: { frames: GraphFrame[] }) {
  if (frames.length === 0) return null;
  return (
    <ViewportPortal>
      {frames.map((frame) => (
        <div
          key={frame.key}
          data-frame={frame.kind}
          style={{
            position: "absolute",
            transform: `translate(${frame.x}px, ${frame.y}px)`,
            width: frame.width,
            height: frame.height,
            zIndex: -1,
            boxSizing: "border-box",
            pointerEvents: "none",
            borderRadius: "var(--mantine-radius-md)",
            border: LINE[frame.kind],
            background: frame.kind === "schema" ? "transparent" : "light-dark(rgb(0 0 0 / 3%), rgb(255 255 255 / 4%))",
          }}
        >
          <span
            title={frame.label}
            style={{
              position: "absolute",
              top: 6,
              left: 12,
              maxWidth: "calc(100% - 24px)",
              overflow: "hidden",
              textOverflow: "ellipsis",
              whiteSpace: "nowrap",
              fontSize: "var(--mantine-font-size-xs)",
              fontWeight: 600,
              letterSpacing: "0.04em",
              color: "var(--mantine-color-dimmed)",
            }}
          >
            {frame.label}
          </span>
        </div>
      ))}
    </ViewportPortal>
  );
}
