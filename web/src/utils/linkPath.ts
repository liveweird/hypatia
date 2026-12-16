import { getBezierPath, type EdgeProps } from "@xyflow/react";
import { GRAPH_NODE_HEIGHT } from "./graphLayout";

/** How far a backward edge swings out beside its nodes. */
const SWING = 80;

/**
 * The path of an edge and the place of its label. A forward edge is the usual curve; one that leads back to the
 * left would cross the boxes between its ends, so it goes around them: over the row when both ends share it, else
 * between the rows.
 */
export function linkPath({
  sourceX,
  sourceY,
  targetX,
  targetY,
  sourcePosition,
  targetPosition,
}: Pick<EdgeProps, "sourceX" | "sourceY" | "targetX" | "targetY" | "sourcePosition" | "targetPosition">): [string, number, number] {
  if (targetX >= sourceX) {
    const [path, labelX, labelY] = getBezierPath({ sourceX, sourceY, sourcePosition, targetX, targetY, targetPosition });
    return [path, labelX, labelY];
  }
  const sameRow = Math.abs(sourceY - targetY) < GRAPH_NODE_HEIGHT;
  const middleY = sameRow ? Math.min(sourceY, targetY) - GRAPH_NODE_HEIGHT * 0.9 : (sourceY + targetY) / 2;
  const middleX = (sourceX + targetX) / 2;
  const path =
    `M ${sourceX} ${sourceY} C ${sourceX + SWING} ${sourceY} ${sourceX + SWING} ${middleY} ${middleX} ${middleY} ` +
    `C ${targetX - SWING} ${middleY} ${targetX - SWING} ${targetY} ${targetX} ${targetY}`;
  return [path, middleX, middleY];
}
