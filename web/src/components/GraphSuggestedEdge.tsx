import { BaseEdge, type EdgeProps } from "@xyflow/react";
import { linkPath } from "../utils/linkPath";

/** Where the label of a suggested line stands off the middle, so it never covers the label of the confirmed line it follows. */
const LABEL_OFFSET = { ADD: -14, REMOVE: 14 } as const;

/**
 * A line of suggested links, drawn along the same path as a confirmed one, so a suggested removal lies under the line it would
 * take away. Its label is moved off the middle: the confirmed line's count is there.
 */
export default function GraphSuggestedEdge(props: EdgeProps) {
  const [path, labelX, labelY] = linkPath(props);
  const { label, labelStyle, labelBgStyle, markerEnd, style, interactionWidth } = props;
  const action = (props.data as { line?: { action?: keyof typeof LABEL_OFFSET } } | undefined)?.line?.action ?? "ADD";
  return (
    <BaseEdge
      {...{ path, label, labelStyle, labelBgStyle, markerEnd, style, interactionWidth }}
      labelX={labelX}
      labelY={labelY + LABEL_OFFSET[action]}
    />
  );
}
