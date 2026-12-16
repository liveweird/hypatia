import { describe, expect, test } from "vitest";
import {
  GRAPH_NODE_HEIGHT,
  GRAPH_NODE_WIDTH,
  isVirtualized,
  LARGE_GRAPH_NODES,
  layoutOptions,
  layoutPositions,
  type LayoutRequest,
} from "./graphLayout";

describe("layoutPositions with optional clusters", () => {
  test("compound-layouts one real group beside an ungrouped node", () => {
    const positions = layoutPositions({
      nodes: [{ id: "root", cluster: "root" }, { id: "child", cluster: "root" }, { id: "solo" }],
      edges: [{ sourceId: "child", targetId: "root" }],
    });
    expect(Object.keys(positions).sort()).toEqual(["child", "root", "solo"]);
    expect(Object.values(positions).every((position) => Number.isFinite(position.x) && Number.isFinite(position.y))).toBe(true);
  });

  test("allocates dagre's internal group ids without colliding with real node ids", () => {
    const positions = layoutPositions({
      nodes: [
        { id: "group|commerce", cluster: "group|commerce" },
        { id: "node|checkout", cluster: "group|commerce" },
        // This was the old synthetic id for the hierarchy-root key above, but is also a valid
        // node id of its own.
        { id: "cluster:group|commerce" },
        // Also occupy the allocator's preferred generated id: it must probe to the next free id.
        { id: "__hypatia_layout_cluster_0" },
      ],
      edges: [{ sourceId: "node|checkout", targetId: "group|commerce" }],
    });
    expect(Object.keys(positions).sort()).toEqual([
      "__hypatia_layout_cluster_0",
      "cluster:group|commerce",
      "group|commerce",
      "node|checkout",
    ]);
    expect(Object.values(positions).every((position) => Number.isFinite(position.x) && Number.isFinite(position.y))).toBe(true);
    const boxesAreApart = (leftId: string, rightId: string) => {
      const left = positions[leftId];
      const right = positions[rightId];
      return (
        left.x + GRAPH_NODE_WIDTH <= right.x ||
        right.x + GRAPH_NODE_WIDTH <= left.x ||
        left.y + GRAPH_NODE_HEIGHT <= right.y ||
        right.y + GRAPH_NODE_HEIGHT <= left.y
      );
    };
    for (const realUngrouped of ["cluster:group|commerce", "__hypatia_layout_cluster_0"]) {
      expect(boxesAreApart(realUngrouped, "group|commerce")).toBe(true);
      expect(boxesAreApart(realUngrouped, "node|checkout")).toBe(true);
    }
  });
});

describe("layoutPositions", () => {
  const request: LayoutRequest = {
    nodes: [
      { id: "a", cluster: "alpha" },
      { id: "b", cluster: "alpha" },
      { id: "x", cluster: "beta" },
    ],
    edges: [
      { sourceId: "a", targetId: "b" },
      { sourceId: "b", targetId: "x" },
    ],
  };

  test("a two-cluster input gives finite, distinct positions for every node", () => {
    const positions = layoutPositions(request);
    expect(Object.keys(positions).sort()).toEqual(["a", "b", "x"]);
    for (const p of Object.values(positions)) {
      expect(Number.isFinite(p.x)).toBe(true);
      expect(Number.isFinite(p.y)).toBe(true);
    }
    const spots = new Set(Object.values(positions).map((p) => `${p.x}|${p.y}`));
    expect(spots.size).toBe(3);
  });

  test("the request carries only ids and cluster keys, so it survives structured clone", () => {
    const withOptions: LayoutRequest = { ...request, options: { ranker: "tight-tree" } };
    expect(structuredClone(withOptions)).toEqual(withOptions);
  });

  test("the tight-tree ranker and the heuristic switch lay out a compound graph without throwing", () => {
    const positions = layoutPositions({ ...request, options: { ranker: "tight-tree", disableOptimalOrderHeuristic: true } });
    expect(Object.keys(positions)).toHaveLength(3);
  });

  test("a single cluster key never clusters", () => {
    const positions = layoutPositions({
      nodes: [{ id: "a", cluster: "only" }, { id: "b", cluster: "only" }],
      edges: [{ sourceId: "a", targetId: "b" }],
    });
    expect(Object.keys(positions).sort()).toEqual(["a", "b"]);
  });
});

describe("isVirtualized", () => {
  test.each([
    [0, false],
    [LARGE_GRAPH_NODES, false],
    [LARGE_GRAPH_NODES + 1, true],
    [5000, true],
  ])("%i drawn nodes -> %s", (nodes, expected) => {
    expect(isVirtualized(nodes)).toBe(expected);
  });
});

describe("layoutOptions", () => {
  test.each([
    [0, false],
    [1, true],
    [LARGE_GRAPH_NODES, false],
    [LARGE_GRAPH_NODES, true],
    [LARGE_GRAPH_NODES + 1, false],
    [5000, false],
  ])("always tight-tree, never the longest-path ranker, no heuristic switch (%i nodes, showAll %s)", (nodes, showAll) => {
    const options = layoutOptions(nodes, showAll);
    expect(options.ranker).toBe("tight-tree");
    expect(options.disableOptimalOrderHeuristic).toBe(false);
  });

  test("the crossing heuristic is dropped only for Show everything above the gate", () => {
    expect(layoutOptions(LARGE_GRAPH_NODES + 1, true).disableOptimalOrderHeuristic).toBe(true);
    expect(layoutOptions(LARGE_GRAPH_NODES, true).disableOptimalOrderHeuristic).toBe(false);
  });
});
