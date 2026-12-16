import { BaseEdge, type EdgeProps } from "@xyflow/react";
import { linkPath } from "../utils/linkPath";

/** An edge of the catalog graph, drawn along [linkPath]. */
export default function GraphLinkEdge(props: EdgeProps) {
  const [path, labelX, labelY] = linkPath(props);
  const { label, labelStyle, labelBgStyle, markerEnd, style } = props;
  return <BaseEdge {...{ path, labelX, labelY, label, labelStyle, labelBgStyle, markerEnd, style }} />;
}
