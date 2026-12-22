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

  test("a backward edge told how high to pass goes there, and a forward one does not care", () => {
    const [path, x, y] = linkPath({ ...ends, sourceX: 900, sourceY: 0, targetX: 0, targetY: 400, overY: -120 });
    expect(path).toContain("450 -120");
    expect([x, y]).toEqual([450, -120]);
    expect(linkPath({ ...ends, sourceX: 0, sourceY: 0, targetX: 200, targetY: 100, overY: -120 }).slice(1)).toEqual([100, 50]);
  });

  test("an edge back into its own box loops out beside it, its label on the loop", () => {
    const loop = { sourcePosition: Position.Right, targetPosition: Position.Right };
    const [path, x, y] = linkPath({ ...loop, sourceX: 260, sourceY: 68, targetX: 260, targetY: 92 });
    expect(path).toBe("M 260 68 C 300 68 300 92 260 92");
    expect([x, y]).toEqual([290, 80]);
  });

  test("a backward edge to another row passes between the rows", () => {
    expect(linkPath({ ...ends, sourceX: 900, sourceY: 0, targetX: 0, targetY: 400 }).slice(1)).toEqual([450, 200]);
  });
});
