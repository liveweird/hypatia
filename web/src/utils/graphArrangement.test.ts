import { describe, expect, test } from "vitest";
import type { Graph, GraphNode } from "../api/graph";
import type { KeptGraphPosition } from "../api/graphPositions";
import { graph, graphEdge, graphNode } from "../test/graphFixtures";
import { toLayoutRequest, type Rect } from "./catalogGraph";
import { arrange, arrangedOnScreen, isArrangeable, pinned, toKeep } from "./graphArrangement";
import { GRAPH_NODE_HEIGHT, GRAPH_NODE_WIDTH, layoutPositions, type GraphPositions } from "./graphLayout";
import { GRAPH_COORDINATE_MAX } from "./limits";

/** A table of a database: ids 1x are `billing` (1), 2x `crm` (2), 3x `audit` (3). */
function table(id: number, overrides: Partial<GraphNode> = {}): GraphNode {
  const databaseId = Math.floor(id / 10);
  const databaseName = ["billing", "crm", "audit"][databaseId - 1] ?? `db${databaseId}`;
  return graphNode({ id, name: `t${id}`, databaseId, databaseName, schemaId: databaseId, ...overrides });
}

const picture = (ids: number[], edges: [number, number][] = []): Graph =>
  graph({ nodes: ids.map((id) => table(id)), edges: edges.map(([sourceId, targetId]) => graphEdge({ sourceId, targetId })) });

const keptAt = (...places: [assetId: number, x: number, y: number][]) =>
  new Map<number, KeptGraphPosition>(places.map(([assetId, x, y]) => [assetId, { assetId, databaseId: Math.floor(assetId / 10), x, y }]));

/** The automatic layout and the arrangement over it, as the canvas makes them. */
function draw(shown: Graph, kept: ReadonlyMap<number, KeptGraphPosition>) {
  const dagre = layoutPositions(toLayoutRequest(shown, false, kept));
  return { dagre, ...arrange(shown, dagre, kept) };
}

const rects = (positions: GraphPositions): Rect[] =>
  Object.values(positions).map((at) => ({ ...at, width: GRAPH_NODE_WIDTH, height: GRAPH_NODE_HEIGHT }));

function overlaps(all: Rect[]): [Rect, Rect][] {
  return all.flatMap((a, i) =>
    all
      .slice(i + 1)
      .filter((b) => a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height)
      .map((b): [Rect, Rect] => [a, b]),
  );
}

const live = (positions: GraphPositions, moved: GraphPositions = {}) =>
  Object.entries({ ...positions, ...moved }).map(([id, position]) => ({ id, position }));

const NOTHING = new Map<number, KeptGraphPosition>();

describe("arrange with nothing kept on screen", () => {
  const shown = picture([10, 11, 12, 20, 21], [[10, 11], [20, 21]]);

  test("is the automatic layout exactly, with no offset", () => {
    const { dagre, positions, offsets } = draw(shown, NOTHING);
    expect(positions).toStrictEqual(dagre);
    expect(dagre).toStrictEqual(layoutPositions(toLayoutRequest(shown, false)));
    expect([...offsets]).toStrictEqual([
      [1, { x: 0, y: 0 }],
      [2, { x: 0, y: 0 }],
    ]);
  });

  test("is it still when what is kept is of a database that is not shown", () => {
    const { dagre, positions } = draw(shown, keptAt([30, 5, 5]));
    expect(positions).toStrictEqual(dagre);
  });

  test("is it still when the kept boxes of a shown database are all hidden, and a drop is kept beside them", () => {
    // Asset 19 is kept and not in the graph: filtered out, removed or beyond the cap.
    const kept = keptAt([19, 1000, 500]);
    const shown = picture([10, 11], [[10, 11]]);
    const { dagre, positions, offsets } = draw(shown, kept);
    expect(positions).toStrictEqual(dagre);

    const entries = toKeep(["10"], live(positions), shown, kept, offsets);
    expect(Math.min(...entries.map((e) => e.x))).toBe(1000 + GRAPH_NODE_WIDTH + 120);
    expect(Math.min(...entries.map((e) => e.y))).toBe(500);
    // Their places to one another are the drawn ones.
    const [a, b] = entries;
    expect([b.x - a.x, b.y - a.y]).toEqual([dagre["11"].x - dagre["10"].x, dagre["11"].y - dagre["10"].y]);
  });
});

describe("arrange with kept boxes", () => {
  test("draws them where they were kept and the rest as one piece to their right, tops aligned", () => {
    const shown = picture([10, 11, 12, 13], [[12, 13], [10, 12]]);
    const kept = keptAt([10, 40, 700], [11, 40, 900]);
    const { dagre, positions } = draw(shown, kept);
    expect([positions["10"], positions["11"]]).toEqual([
      { x: 40, y: 700 },
      { x: 40, y: 900 },
    ]);
    const left = Math.min(positions["12"].x, positions["13"].x);
    expect(left).toBe(40 + GRAPH_NODE_WIDTH + 120);
    expect(Math.min(positions["12"].y, positions["13"].y)).toBe(700);
    // Rigid: the two keep the places to one another that dagre gave them.
    expect(positions["13"].x - positions["12"].x).toBe(dagre["13"].x - dagre["12"].x);
    expect(positions["13"].y - positions["12"].y).toBe(dagre["13"].y - dagre["12"].y);
    expect(overlaps(rects(positions))).toEqual([]);
  });

  test("puts the rest past a kept box that is not shown, and past one kept for an asset that is not in the graph", () => {
    const shown = picture([10, 12]);
    const near = draw(shown, keptAt([10, 0, 0])).positions["12"];
    const far = draw(shown, keptAt([10, 0, 0], [11, 2000, 0])).positions["12"];
    expect(near.x).toBe(GRAPH_NODE_WIDTH + 120);
    expect(far.x).toBe(2000 + GRAPH_NODE_WIDTH + 120);
    // One kept for a database that is not shown takes no room, and draws nothing.
    const other = draw(shown, keptAt([10, 0, 0], [21, 9000, 0]));
    expect(other.positions["12"].x).toBe(GRAPH_NODE_WIDTH + 120);
    expect(Object.keys(other.positions).sort()).toEqual(["10", "12"]);
  });

  test("keeps negative coordinates as they are", () => {
    const shown = picture([10, 11, 12]);
    const kept = keptAt([10, -900, -400], [11, -600, -100]);
    const { positions, offsets } = draw(shown, kept);
    expect(positions["10"]).toEqual({ x: -900, y: -400 });
    expect(positions["12"]).toEqual({ x: -600 + GRAPH_NODE_WIDTH + 120, y: -400 });
    expect(offsets.get(1)).toEqual({ x: 0, y: 0 });
    const [entry] = toKeep(["10"], live(positions, { "10": { x: -1200.6, y: -2.5 } }), shown, new Set([10, 11, 12]), offsets);
    expect(entry).toEqual({ assetId: 10, databaseId: 1, x: -1201, y: -2 });
  });

  test("does not depend on the order of the boxes or of what is kept", () => {
    const ids = [10, 11, 12, 20, 21, 30, 31];
    const kept = keptAt([10, 0, 0], [19, 700, 300], [20, -50, 20], [39, 10, 10]);
    const forward = picture(ids);
    const dagre = layoutPositions(toLayoutRequest(forward, false, kept));
    const a = arrange(forward, dagre, kept);
    const b = arrange(picture([...ids].reverse()), dagre, new Map([...kept].reverse()));
    expect(b.positions).toEqual(a.positions);
    expect(new Map([...b.offsets].sort())).toEqual(new Map([...a.offsets].sort()));
  });
});

describe("arrange with several databases", () => {
  // crm and billing are arranged; audit is not, and a second unarranged one neither.
  const shown = picture([10, 11, 20, 21, 30, 31, 40, 41], [[10, 11], [20, 21], [30, 31], [11, 31]]);
  const kept = keptAt([10, 500, 500], [21, -3000, 80]);

  const boxOf = (positions: GraphPositions, ids: number[]) => {
    const own = ids.map((id) => positions[String(id)]);
    const left = Math.min(...own.map((p) => p.x));
    const top = Math.min(...own.map((p) => p.y));
    return { left, top, bottom: Math.max(...own.map((p) => p.y)) + GRAPH_NODE_HEIGHT };
  };

  test("stacks the arranged ones by name and then the rest, left edges aligned, with no box over another", () => {
    const { positions } = draw(shown, kept);
    const billing = boxOf(positions, [10, 11]);
    const crm = boxOf(positions, [20, 21]);
    const rest = boxOf(positions, [30, 31, 40, 41]);
    expect(positions["10"]).toEqual({ x: 500, y: 500 });
    expect([crm.left, rest.left]).toEqual([billing.left, billing.left]);
    expect([crm.top, rest.top]).toEqual([billing.bottom + 120, crm.bottom + 120]);
    expect(overlaps(rects(positions))).toEqual([]);
  });

  test("orders two arranged databases of one name by id", () => {
    const twins = graph({ nodes: [table(20, { databaseName: "same" }), table(10, { databaseName: "same" })], edges: [] });
    const { positions } = draw(twins, keptAt([10, 0, 0], [20, 0, 0]));
    expect(positions["20"].y).toBe(GRAPH_NODE_HEIGHT + 120);
  });
});

describe("toKeep", () => {
  const shown = picture([10, 11, 12, 20]);

  test("keeps the moved box and every other shown box of its database that has no position yet", () => {
    const { positions, offsets } = draw(shown, NOTHING);
    const entries = toKeep(["11"], live(positions, { "11": { x: 300.4, y: 200.5 } }), shown, NOTHING, offsets);
    expect(entries.map((e) => e.assetId).sort()).toEqual([10, 11, 12]);
    expect(entries.find((e) => e.assetId === 11)).toEqual({ assetId: 11, databaseId: 1, x: 300, y: 201 });
  });

  test("keeps only the moved box once its database is kept", () => {
    const kept = keptAt([10, 0, 0], [11, 0, 100], [12, 0, 200]);
    const { positions, offsets } = draw(shown, kept);
    expect(toKeep(["11"], live(positions, { "11": { x: 5, y: 5 } }), shown, kept, offsets)).toEqual([{ assetId: 11, databaseId: 1, x: 5, y: 5 }]);
  });

  test("keeps nothing when nothing moved, and nothing for a box that is not in the graph", () => {
    const { positions, offsets } = draw(shown, NOTHING);
    expect(toKeep([], live(positions), shown, NOTHING, offsets)).toEqual([]);
    expect(toKeep(["99"], live(positions, { "99": { x: 1, y: 1 } }), shown, NOTHING, offsets)).toEqual([]);
  });

  test("never answers a place the server would refuse, nor a negative zero", () => {
    const { offsets } = draw(shown, NOTHING);
    const [entry] = toKeep(["20"], [{ id: "20", position: { x: 5_000_000, y: -0.2 } }], shown, NOTHING, offsets);
    expect(entry.x).toBe(GRAPH_COORDINATE_MAX);
    expect(Object.is(entry.y, 0)).toBe(true);
    const [far] = toKeep(["20"], [{ id: "20", position: { x: -5_000_000, y: 0 } }], shown, NOTHING, offsets);
    expect(far.x).toBe(-GRAPH_COORDINATE_MAX);
  });

  test("keeps places that arrange draws again as they were kept, across stacked databases", () => {
    const shown = picture([10, 11, 20, 21, 30], [[10, 11], [20, 21]]);
    const before = keptAt([10, 100, 100], [20, -40, 900], [39, 0, 0]);
    const first = draw(shown, before);
    // Every database is touched: each keeps the rest of its boxes, audit beside the hidden one.
    const entries = toKeep(["10", "20", "30"], live(first.positions), shown, before, first.offsets);
    const after = new Map([...before, ...entries.map((e) => [e.assetId, e] as const)]);
    expect(entries.find((e) => e.assetId === 10)).toMatchObject({ x: 100, y: 100 });
    expect(entries.find((e) => e.assetId === 20)).toMatchObject({ x: -40, y: 900 });

    const second = draw(shown, after);
    const again = toKeep(["10", "11", "20", "21", "30"], live(second.positions), shown, after, second.offsets);
    for (const entry of again) expect(entry).toEqual(after.get(entry.assetId));
    expect(overlaps(rects(second.positions))).toEqual([]);
  });
});

describe("a newer graph of the picture on screen", () => {
  /** What the canvas does on a refetch: pin what is on screen, lay out only what is new, keep the offsets. */
  function again(before: ReturnType<typeof draw>, was: Graph, now: Graph, kept: ReadonlyMap<number, KeptGraphPosition>) {
    const places = pinned(kept, live(before.positions), was, before.offsets);
    const dagre = layoutPositions(toLayoutRequest(now, false, places));
    return arrange(now, dagre, places, before.offsets);
  }

  const still = (before: GraphPositions, after: GraphPositions) => {
    for (const [id, at] of Object.entries(before)) {
      expect(after[id].x, id).toBeCloseTo(at.x, 6);
      expect(after[id].y, id).toBeCloseTo(at.y, 6);
    }
  };

  test("moves nothing after a drop among several databases, though a reload would stack them again", () => {
    const shown = picture([10, 11, 20, 21, 30, 31], [[10, 11], [20, 21], [30, 31]]);
    const first = draw(shown, NOTHING);
    // Only crm (the second database) is moved: a reload would put it above billing.
    const entries = toKeep(["20"], live(first.positions, { "20": { x: 900, y: 50 } }), shown, NOTHING, first.offsets);
    const kept = new Map(entries.map((e) => [e.assetId, e]));
    const positions: GraphPositions = { ...first.positions, "20": { x: 900, y: 50 } };
    const dropped = { ...first, positions };
    const after = again(dropped, shown, shown, kept);
    still(dropped.positions, after.positions);
    expect(after.offsets).toEqual(first.offsets);
    expect(draw(shown, kept).positions["10"]).not.toEqual(dropped.positions["10"]);
  });

  test("moves nothing of a database whose kept boxes were all hidden", () => {
    const shown = picture([10, 11], [[10, 11]]);
    const before = keptAt([19, 1000, 500]);
    const first = draw(shown, before);
    const entries = toKeep(["10"], live(first.positions), shown, before, first.offsets);
    const after = again(first, shown, shown, new Map([...before, ...entries.map((e) => [e.assetId, e] as const)]));
    still(first.positions, after.positions);
    expect(Object.keys(after.positions)).toEqual(["10", "11"]);
  });

  test("puts a new box right of everything on the canvas, level with its database", () => {
    const was = picture([10, 11, 20], [[10, 11]]);
    const kept = keptAt([10, 0, 0], [11, 900, 300], [20, 0, 0]);
    const first = draw(was, kept);
    const now = picture([10, 11, 12, 20, 21], [[10, 11]]);
    const after = again(first, was, now, kept);
    still(first.positions, after.positions);
    expect(after.positions["12"].x).toBeGreaterThanOrEqual(900 + GRAPH_NODE_WIDTH + 120);
    expect(after.positions["12"].y).toBe(first.positions["10"].y);
    expect(after.positions["21"].y).toBe(first.positions["20"].y);
    expect(overlaps(rects(after.positions))).toEqual([]);
  });

  test("puts a database that is new to the picture under all of it", () => {
    const was = picture([20, 21]);
    const kept = keptAt([20, 0, 0], [21, 0, 500]);
    const first = draw(was, kept);
    const after = again(first, was, picture([10, 20, 21]), kept);
    still(first.positions, after.positions);
    expect(after.positions["10"]).toEqual({ x: 0, y: 500 + GRAPH_NODE_HEIGHT + 120 });
  });
});

describe("back to automatic", () => {
  test("counts everything kept for the databases on screen, and what of it is not shown", () => {
    const kept = keptAt([10, 0, 0], [19, 0, 0], [29, 0, 0], [30, 0, 0]);
    expect(arrangedOnScreen(picture([10, 11, 20]), kept)).toEqual({ databaseIds: [1, 2], boxes: 3, hidden: 2 });
    expect(arrangedOnScreen(picture([40]), kept)).toEqual({ databaseIds: [], boxes: 0, hidden: 0 });
  });

  test("a picture around one asset is not arranged", () => {
    expect([isArrangeable(undefined), isArrangeable(10)]).toEqual([true, false]);
  });
});
