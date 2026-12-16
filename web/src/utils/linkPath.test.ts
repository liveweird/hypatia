import { describe, expect, test } from "vitest";
import { Position } from "@xyflow/react";
import { linkPath } from "./linkPath";
import { GRAPH_NODE_HEIGHT } from "./graphLayout";

const ends = { sourcePosition: Position.Right, targetPosition: Position.Left };

describe("linkPath", () => {
  test("a forward edge is the usual curve with its label half way", () => {
    const [path, x, y] = linkPath({ ...ends, sourceX: 0, sourceY: 0, targetX: 200, targetY: 100 });
    expect(path).toMatch(/^M0,0 C/);
    expect([x, y]).toEqual([100, 50]);
  });

  test("a backward edge in one row goes over the boxes between its ends", () => {
    const [path, x, y] = linkPath({ ...ends, sourceX: 900, sourceY: 50, targetX: 0, targetY: 60 });
    expect(path).toMatch(/^M 900 50 .* 0 60$/);
    expect(x).toBe(450);
    expect(y).toBeLessThan(50 - GRAPH_NODE_HEIGHT / 2);
  });

  test("a backward edge to another row passes between the rows", () => {
    expect(linkPath({ ...ends, sourceX: 900, sourceY: 0, targetX: 0, targetY: 400 }).slice(1)).toEqual([450, 200]);
  });
});
