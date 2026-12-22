import { getBezierPath, Position, type EdgeProps } from "@xyflow/react";
import { GRAPH_NODE_HEIGHT } from "./graphLayout";

/** How far an edge from a box back into itself swings out beside it. */
const LOOP = 40;
/** How far a backward edge swings out beside its nodes. */
const SWING = 80;

/**
 * The path of an edge and the place of its label. A forward edge is the usual curve; one that leads back to the
 * left would cross the boxes between its ends, so it goes around them: over the row when both ends share it, else
 * between the rows. A canvas whose boxes have their own heights says with `overY` how high the edge has to pass. An
 * edge that ends on the right side of its target comes from the same box, and loops out beside it.
 */
export function linkPath({
  sourceX,
  sourceY,
  targetX,
  targetY,
  sourcePosition,
  targetPosition,
  overY,
}: Pick<EdgeProps, "sourceX" | "sourceY" | "targetX" | "targetY" | "sourcePosition" | "targetPosition"> & {
  overY?: number;
}): [string, number, number] {
  if (targetPosition === Position.Right) {
    const bulge = Math.max(sourceX, targetX) + LOOP;
    const loop = `M ${sourceX} ${sourceY} C ${bulge} ${sourceY} ${bulge} ${targetY} ${targetX} ${targetY}`;
    return [loop, bulge - LOOP / 4, (sourceY + targetY) / 2];
  }
  if (targetX >= sourceX) {
    const [path, labelX, labelY] = getBezierPath({ sourceX, sourceY, sourcePosition, targetX, targetY, targetPosition });
    return [path, labelX, labelY];
  }
  const sameRow = Math.abs(sourceY - targetY) < GRAPH_NODE_HEIGHT;
  const middleY = overY ?? (sameRow ? Math.min(sourceY, targetY) - GRAPH_NODE_HEIGHT * 0.9 : (sourceY + targetY) / 2);
  const middleX = (sourceX + targetX) / 2;
  const path =
    `M ${sourceX} ${sourceY} C ${sourceX + SWING} ${sourceY} ${sourceX + SWING} ${middleY} ${middleX} ${middleY} ` +
    `C ${targetX - SWING} ${middleY} ${targetX - SWING} ${targetY} ${targetX} ${targetY}`;
  return [path, middleX, middleY];
}
