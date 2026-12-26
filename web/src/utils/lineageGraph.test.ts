import { describe, expect, test } from "vitest";
import { ownerRef } from "../test/assetFixtures";
import { classificationRef } from "../test/databaseFixtures";
import { lineage, lineageColumn, lineageLink, lineageTable, shopLineage } from "../test/lineageFixtures";
import { GRAPH_NODE_WIDTH, LARGE_GRAPH_NODES, layoutPositions, type GraphPositions } from "./graphLayout";
import type { ColourBy } from "./colourings";
import { colouringOf, NEUTRAL_STROKE, TRANSFORMATION_STYLE } from "./lineageColours";
import {
  columnLabel,
  columnPath,
  endpoints,
  hiddenAt,
  holdsSelection,
  LINEAGE_DETAIL_TABLES,
  LINEAGE_HEADER_HEIGHT,
  LINEAGE_NODE_WIDTH,
  LINEAGE_ROW_HEIGHT,
  LINEAGE_ROWS,
  lineageFrames,
  openedCount,
  openingOf,
  samePicture,
  shapeOf,
  sideHasMore,
  tableLabels,
  toggledBoxes,
  toLineageEdges,
  toLineageLayoutRequest,
  toLineageModel,
  toLineageNodes,
  viewAfterToggle,
  withToggled,
  type LineageModel,
  type Opened,
} from "./lineageGraph";

const NONE: ReadonlySet<number> = new Set();
const CLOSED: Opened = { upstream: [], downstream: [] };

/** Every table in a row, left to right in the order of the answer: enough for what does not test the layout. */
const inARow = (model: LineageModel): GraphPositions =>
  Object.fromEntries([...model.tables.keys()].map((id, index) => [String(id), { x: index * 400, y: 0 }]));

const NOTHING = { expanded: NONE, path: null, selection: null, colouring: colouringOf(null, "none") };
const edgesOf = (model: LineageModel, expanded = NONE, positions = inARow(model)) =>
  toLineageEdges(model, positions, { ...NOTHING, expanded });

const columnLink = (id: number, fromId: number, fromTableId: number, toId: number, toTableId: number) =>
  lineageLink(id, fromId, toId, { fromTableId, toTableId });

/** Two tables, a source with `count` columns and a result with as many, column n feeding column n. */
function wide(count: number, more: Partial<ReturnType<typeof lineage>> = {}) {
  const columns = (base: number, side: "feeds" | "derivedFrom") =>
    Array.from({ length: count }, (_, i) => lineageColumn({ id: base + i, name: `c${i}`, [side]: 1 }));
  return lineage({
    tables: [
      lineageTable({ id: 1, name: "source", feeds: 1, columns: columns(100, "feeds") }),
      lineageTable({ id: 2, name: "result", derivedFrom: 1, columns: columns(200, "derivedFrom") }),
    ],
    flows: [{ fromId: 1, toId: 2, tableLinks: 0, columnLinks: count }],
    links: Array.from({ length: count }, (_, i) => columnLink(i + 1, 100 + i, 1, 200 + i, 2)),
    ...more,
  });
}

const many = (count: number) =>
  lineage({
    tables: Array.from({ length: count }, (_, i) =>
      lineageTable({ id: i + 1, name: `t${i}`, columns: [lineageColumn({ id: 10_000 + i })] }),
    ),
  });

describe("the model of an answer", () => {
  test("a flow holds its table links and its column pairs, and is complete when all its column links are loaded", () => {
    const model = toLineageModel(shopLineage());
    const flow = model.flows.get("1:3")!;
    expect(flow.tableLinks.map((link) => link.id)).toEqual([1]);
    expect(flow.pairs.map((pair) => [pair.fromId, pair.toId])).toEqual([
      [11, 31],
      [12, 32],
    ]);
    expect(flow.complete).toBe(true);
    expect(model.columns.get(33)?.tableId).toBe(3);
    expect(model.detail).toBe(true);
  });

  test("two stored links of one pair are one pair, and a flow with a link that is not loaded is not complete", () => {
    const answer = wide(1, {
      flows: [{ fromId: 1, toId: 2, tableLinks: 0, columnLinks: 3 }],
      links: [columnLink(1, 100, 1, 200, 2), { ...columnLink(2, 100, 1, 200, 2), provenance: "USER" }],
    });
    const flow = toLineageModel(answer).flows.get("1:2")!;
    expect(flow.pairs).toHaveLength(1);
    expect(flow.pairs[0].links.map((link) => link.id)).toEqual([1, 2]);
    expect(flow.complete).toBe(false);
  });

  test("a link without a flow in the answer is left out", () => {
    const model = toLineageModel(wide(1, { flows: [] }));
    expect(model.flows.size).toBe(0);
  });

  test("names a table by its name, by its whole path where two share one, and a column with its table", () => {
    const model = toLineageModel(
      lineage({
        tables: [
          lineageTable({ id: 1, name: "orders", columns: [lineageColumn({ id: 11 })] }),
          lineageTable({ id: 2, name: "orders", databaseName: "crm", schemaName: null }),
          lineageTable({ id: 3, name: "totals" }),
        ],
      }),
    );
    const labels = tableLabels(model);
    expect([...labels.values()]).toEqual(["shop.public.orders", "crm.orders", "totals"]);
    expect(columnLabel(model, 11, labels)).toBe("shop.public.orders.id");
    expect(columnLabel(model, 99, labels)).toBe("99");
  });

  test("columns are drawn up to the limit of tables, above it not", () => {
    expect(toLineageModel(many(LINEAGE_DETAIL_TABLES)).detail).toBe(true);
    expect(toLineageModel(many(LINEAGE_DETAIL_TABLES + 1)).detail).toBe(false);
  });
});

describe("the lines", () => {
  test("a complete pair of tables is drawn column to column, from the source to the result, and its table link is no line", () => {
    const edges = edgesOf(toLineageModel(shopLineage()));
    expect(edges.map((edge) => edge.id)).toEqual(["c:11:31", "c:12:32", "c:21:31", "c:22:33", "c:32:41", "c:33:42"]);
    expect(edges[0]).toMatchObject({ source: "1", target: "3", sourceHandle: "out:11", targetHandle: "in:31", label: undefined });
    expect(edges[0].data?.line).toEqual({ kind: "pair", flow: "1:3", pair: "11:31" });
    expect(edges[0].style?.strokeDasharray).toBe("8 4");
  });

  test("a pair whose column links are not all loaded is one line between the tables, with their count", () => {
    const edges = edgesOf(toLineageModel(wide(3, { flows: [{ fromId: 1, toId: 2, tableLinks: 0, columnLinks: 9 }] })));
    expect(edges.map((edge) => [edge.id, edge.label, edge.sourceHandle, edge.targetHandle])).toEqual([["t:1:2", "×9", "out", "in"]]);
    expect(edges[0].data?.line).toEqual({ kind: "flow", flow: "1:2" });
  });

  test("a flow of tables alone is one line without a count", () => {
    const answer = lineage({
      tables: [lineageTable({ id: 1, feeds: 1 }), lineageTable({ id: 2, name: "view", derivedFrom: 1 })],
      flows: [{ fromId: 1, toId: 2, tableLinks: 1, columnLinks: 0 }],
      links: [lineageLink(1, 1, 2)],
    });
    expect(edgesOf(toLineageModel(answer)).map((edge) => [edge.id, edge.label])).toEqual([["t:1:2", undefined]]);
  });

  test("lines that end behind a 'more' row are merged and counted", () => {
    const model = toLineageModel(wide(LINEAGE_ROWS + 3));
    const edges = edgesOf(model);
    const merged = edges.filter((edge) => edge.id.startsWith("m:"));
    expect(merged.map((edge) => [edge.id, edge.label, edge.data?.line.kind])).toEqual([["m:1:out:more:2:in:more", "×3", "flow"]]);
    expect(edges).toHaveLength(LINEAGE_ROWS + 1);
    // With one table opened, the lines from its rows end at the other's "more" row, one each.
    const opened = edgesOf(model, new Set([1])).filter((edge) => edge.id.startsWith("m:"));
    expect(opened.map((edge) => [edge.sourceHandle, edge.targetHandle, edge.label])).toEqual([
      ["out:110", "in:more", "×1"],
      ["out:111", "in:more", "×1"],
      ["out:112", "in:more", "×1"],
    ]);
  });

  test("a flow inside one table runs from a row back to a row, and only between drawn ones", () => {
    const columns = Array.from({ length: LINEAGE_ROWS + 1 }, (_, i) => lineageColumn({ id: 100 + i, name: `c${i}` }));
    const answer = lineage({
      tables: [lineageTable({ id: 1, columns })],
      flows: [{ fromId: 1, toId: 1, tableLinks: 0, columnLinks: 2 }],
      links: [columnLink(1, 100, 1, 101, 1), columnLink(2, 100, 1, 100 + LINEAGE_ROWS, 1)],
    });
    const edges = edgesOf(toLineageModel(answer));
    expect(edges.map((edge) => [edge.id, edge.sourceHandle, edge.targetHandle])).toEqual([["c:100:101", "out:100", "self:101"]]);
    // Neither as boxes nor when not every link of it is loaded has it a line of its own.
    const partial = toLineageModel({ ...answer, flows: [{ fromId: 1, toId: 1, tableLinks: 0, columnLinks: 5 }] });
    expect(edgesOf(partial)).toEqual([]);
    expect(edgesOf({ ...toLineageModel(answer), detail: false })).toEqual([]);
  });

  test("as boxes, every pair of tables is one line between them", () => {
    const model = { ...toLineageModel(shopLineage()), detail: false };
    expect(edgesOf(model).map((edge) => [edge.id, edge.label])).toEqual([
      ["t:1:3", "×2"],
      ["t:2:3", "×2"],
      ["t:3:4", "×2"],
    ]);
  });

  test("a line that leads back to the left passes above the boxes between its ends", () => {
    const model = toLineageModel(shopLineage());
    const positions: GraphPositions = {
      "1": { x: 800, y: 100 },
      "2": { x: 400, y: -30 },
      "3": { x: 0, y: 100 },
      "4": { x: 1200, y: 100 },
    };
    const edges = edgesOf(model, NONE, positions);
    // From `orders` back to `order_totals`: the highest box in between is `order_items`.
    expect(edges.find((edge) => edge.id === "c:11:31")?.data?.overY).toBe(-70);
    expect(edges.find((edge) => edge.id === "c:32:41")?.data?.overY).toBeUndefined();
  });

  test("a lit path makes its lines heavy and fades the others", () => {
    const model = toLineageModel(shopLineage());
    const edges = toLineageEdges(model, inARow(model), { ...NOTHING, path: columnPath(model, 33) });
    const look = (id: string) => {
      const edge = edges.find((candidate) => candidate.id === id)!;
      return [edge.style?.strokeWidth, edge.style?.opacity, edge.className];
    };
    expect(look("c:22:33")).toEqual([2.5, 1, "lineage-lit"]);
    expect(look("c:11:31")).toEqual([1.5, 0.2, "lineage-off"]);
  });
});

describe("what is chosen", () => {
  const model = toLineageModel(shopLineage());
  const chosen = (selection: Parameters<typeof holdsSelection>[1], path = columnPath(model, 33)) =>
    toLineageEdges(model, inARow(model), { ...NOTHING, path, selection })
      .filter((edge) => edge.className === "lineage-chosen")
      .map((edge) => [edge.id, edge.style?.strokeWidth, edge.style?.opacity]);

  test("a chosen flow draws all of its lines heavier and unfaded, also off a lit path", () => {
    expect(chosen({ kind: "flow", flow: "1:3" })).toEqual([
      ["c:11:31", 4.5, 1],
      ["c:12:32", 4.5, 1],
    ]);
  });

  test("a chosen pair draws the line that carries it, merged or between the tables too; a chosen table no line", () => {
    expect(chosen({ kind: "pair", flow: "1:3", pair: "12:32" })).toEqual([["c:12:32", 4.5, 1]]);
    expect(chosen({ kind: "table", tableId: 1 })).toEqual([]);
    const merged = toLineageModel(wide(LINEAGE_ROWS + 3));
    const view = { ...NOTHING, selection: { kind: "pair", flow: "1:2", pair: "111:211" } as const };
    expect(toLineageEdges(merged, inARow(merged), view).filter((edge) => edge.className === "lineage-chosen").map((edge) => edge.id)).toEqual([
      "m:1:out:more:2:in:more",
    ]);
    expect(toLineageEdges({ ...merged, detail: false }, inARow(merged), view).map((edge) => [edge.id, edge.className])).toEqual([
      ["t:1:2", "lineage-chosen"],
    ]);
  });

  test("an answer holds a selection while it has what was chosen", () => {
    expect(holdsSelection(model, { kind: "table", tableId: 4 })).toBe(true);
    expect(holdsSelection(model, { kind: "table", tableId: 9 })).toBe(false);
    expect(holdsSelection(model, { kind: "flow", flow: "1:3" })).toBe(true);
    expect(holdsSelection(model, { kind: "flow", flow: "3:1" })).toBe(false);
    expect(holdsSelection(model, { kind: "pair", flow: "1:3", pair: "11:31" })).toBe(true);
    expect(holdsSelection(model, { kind: "pair", flow: "1:3", pair: "22:33" })).toBe(false);
    expect(holdsSelection(model, { kind: "pair", flow: "3:1", pair: "11:31" })).toBe(false);
  });
});

describe("the boxes", () => {
  test("a box is as high as its header and its rows, a long one with a 'more' row until it is opened", () => {
    const model = toLineageModel(wide(LINEAGE_ROWS + 2));
    const table = model.tables.get(1)!;
    expect(shapeOf(model, table, NONE)).toMatchObject({ toggle: "more", height: LINEAGE_HEADER_HEIGHT + (LINEAGE_ROWS + 1) * LINEAGE_ROW_HEIGHT });
    expect(shapeOf(model, table, new Set([1]))).toMatchObject({ toggle: "fewer", height: LINEAGE_HEADER_HEIGHT + (LINEAGE_ROWS + 3) * LINEAGE_ROW_HEIGHT });
    expect(shapeOf({ ...model, detail: false }, table, NONE).height).toBe(LINEAGE_HEADER_HEIGHT + LINEAGE_ROW_HEIGHT);
    expect(shapeOf(model, lineageTable(), NONE).height).toBe(LINEAGE_HEADER_HEIGHT);
  });

  test("the layout gets a size per box, no edge for a flow inside a table, and groups only when there are two databases", () => {
    const answer = shopLineage();
    const inside = { ...answer, flows: [...answer.flows, { fromId: 3, toId: 3, tableLinks: 0, columnLinks: 1 }] };
    const one = toLineageLayoutRequest(toLineageModel(inside), NONE, false);
    expect(one.nodes[0]).toEqual({ id: "1", width: LINEAGE_NODE_WIDTH, height: LINEAGE_HEADER_HEIGHT + 2 * LINEAGE_ROW_HEIGHT });
    expect(one.edges).toEqual([
      { sourceId: "1", targetId: "3" },
      { sourceId: "2", targetId: "3" },
      { sourceId: "3", targetId: "4" },
    ]);
    expect(one.clusters).toEqual([]);
    const two = toLineageLayoutRequest(
      toLineageModel({ ...answer, tables: answer.tables.map((table) => (table.id === 4 ? { ...table, databaseId: 2 } : table)) }),
      NONE,
      false,
    );
    expect(two.clusters).toEqual([{ key: "database:1" }, { key: "database:2" }]);
    expect(two.nodes.map((node) => node.cluster)).toEqual(["database:1", "database:1", "database:1", "database:2"]);
    // Sources stand left of their results.
    const at = layoutPositions(one);
    expect(at["1"].x + LINEAGE_NODE_WIDTH).toBeLessThan(at["3"].x);
    expect(at["3"].x).toBeLessThan(at["4"].x);
    expect(LINEAGE_NODE_WIDTH).toBeGreaterThan(GRAPH_NODE_WIDTH);
  });

  test("a box declares where its lines end, at the places it draws them", () => {
    const model = toLineageModel(wide(LINEAGE_ROWS + 2));
    const [node] = toLineageNodes(model, {}, NOTHING, CLOSED);
    expect(node.measured).toEqual({ width: LINEAGE_NODE_WIDTH, height: node.data.height });
    expect(node.handles).toBe(node.data.handles);
    const handle = (id: string) => node.data.handles.find((candidate) => candidate.id === id)!;
    expect(handle("in")).toMatchObject({ type: "target", x: -3, y: LINEAGE_HEADER_HEIGHT / 2 - 3 });
    expect(handle("out:101")).toMatchObject({ type: "source", x: LINEAGE_NODE_WIDTH - 3, y: LINEAGE_HEADER_HEIGHT + LINEAGE_ROW_HEIGHT * 1.5 - 3 });
    expect(handle("self:101")).toMatchObject({ type: "target", x: LINEAGE_NODE_WIDTH - 3 });
    expect(handle("out:more").y).toBe(LINEAGE_HEADER_HEIGHT + LINEAGE_ROW_HEIGHT * (LINEAGE_ROWS + 0.5) - 3);
    expect(node.data.handles.some((candidate) => candidate.id === "out:110")).toBe(false);
  });

  test("a box says what of its sources and results is not on screen", () => {
    const answer = shopLineage();
    const tables = answer.tables.map((table) => (table.id === 3 ? { ...table, derivedFrom: 5, feeds: 3 } : table));
    const nodes = toLineageNodes(toLineageModel({ ...answer, tables, focusId: 3 }), {}, { ...NOTHING, selection: { kind: "table", tableId: 3 } }, CLOSED);
    const totals = nodes.find((node) => node.id === "3")!.data;
    expect([totals.hiddenSources, totals.hiddenResults, totals.focused, totals.selected]).toEqual([3, 2, true, true]);
    expect(nodes[0].data.hiddenSources).toBe(0);
  });

  test("a canvas so large that it is virtualized declares nothing, and draws boxes", () => {
    const model = toLineageModel(many(LARGE_GRAPH_NODES + 1));
    const [node] = toLineageNodes(model, {}, NOTHING, CLOSED);
    expect(node.handles).toBeUndefined();
    expect(node.measured).toBeUndefined();
    expect(node.data.columnCount).toBe(1);
    expect(node.data.rows).toEqual([]);
  });

  test("the frames of the databases hold their boxes", () => {
    const model = toLineageModel(shopLineage());
    const frames = lineageFrames(model, inARow(model), NONE);
    expect(frames).toHaveLength(1);
    expect(frames[0]).toMatchObject({ kind: "database", label: "shop", x: -16, y: -32, width: 3 * 400 + LINEAGE_NODE_WIDTH + 32 });
  });
});

describe("where flows start and end", () => {
  test("by name: a start feeds and is fed by nothing, an end the other way round", () => {
    const { starts, ends } = endpoints(toLineageModel(shopLineage()));
    expect(starts.map((table) => table.name)).toEqual(["order_items", "orders"]);
    expect(ends.map((table) => table.name)).toEqual(["customer_totals"]);
  });

  test("one more step brings something only where a table on that side has more than is shown", () => {
    const answer = shopLineage({ focusId: 4 });
    expect(sideHasMore(toLineageModel(answer), "upstream")).toBe(false);
    expect(sideHasMore(toLineageModel(answer), "downstream")).toBe(false);
    // Two steps short: `order_totals` has sources that are not here.
    const short = shopLineage({ focusId: 4, tables: answer.tables.slice(2), flows: [answer.flows[2]] });
    expect(sideHasMore(toLineageModel(short), "upstream")).toBe(true);
    expect(sideHasMore(toLineageModel(short), "downstream")).toBe(false);
    expect(sideHasMore(toLineageModel(shopLineage()), "upstream")).toBe(false);
  });
});

describe("the path of a column", () => {
  const model = toLineageModel(shopLineage());

  test("is what it comes from and what it feeds, walked apart: another result of a source is not on it", () => {
    const path = columnPath(model, 33)!;
    expect([...path.columns].sort((a, b) => a - b)).toEqual([22, 33, 42]);
    expect([path.up, path.down, path.beyondUp, path.beyondDown]).toEqual([1, 1, 0, 0]);
    // `orders.id` feeds the view's order id; `order_items.order_id` is the other source of it, and stays off the path of `orders.id`.
    expect([...columnPath(model, 11)!.columns].sort((a, b) => a - b)).toEqual([11, 31]);
    expect([...columnPath(model, 11)!.pairs]).toEqual(["11:31"]);
  });

  test("ends in a cycle, and takes both ways of a diamond once", () => {
    const columns = [1, 2, 3, 4].map((id) => lineageColumn({ id, name: `c${id}` }));
    const answer = lineage({
      tables: columns.map((column) => lineageTable({ id: 100 + column.id, columns: [column] })),
      flows: [
        [1, 2],
        [1, 3],
        [2, 4],
        [3, 4],
        [4, 1],
      ].map(([from, to]) => ({ fromId: 100 + from, toId: 100 + to, tableLinks: 0, columnLinks: 1 })),
      links: [
        [1, 2],
        [1, 3],
        [2, 4],
        [3, 4],
        [4, 1],
      ].map(([from, to], i) => columnLink(i + 1, from, 100 + from, to, 100 + to)),
    });
    const path = columnPath(toLineageModel(answer), 1)!;
    expect([path.up, path.down]).toEqual([3, 3]);
    expect(path.columns.size).toBe(4);
    expect(path.pairs.size).toBe(5);
  });

  test("says how many sources and results of its columns are beyond the picture", () => {
    const answer = shopLineage();
    const tables = answer.tables.map((table) =>
      table.id === 3
        ? { ...table, columns: table.columns.map((column) => (column.id === 33 ? { ...column, derivedFrom: 3, feeds: 2 } : column)) }
        : table,
    );
    const path = columnPath(toLineageModel({ ...answer, tables }), 33)!;
    expect([path.beyondUp, path.beyondDown]).toEqual([2, 1]);
    expect([path.beyondUpTable, path.beyondDownTable]).toEqual([3, 3]);
    // Where only a column further along has more, that column's table is named.
    const further = answer.tables.map((table) =>
      table.id === 2 ? { ...table, columns: table.columns.map((column) => (column.id === 22 ? { ...column, derivedFrom: 1 } : column)) } : table,
    );
    const along = columnPath(toLineageModel({ ...answer, tables: further }), 33)!;
    expect([along.beyondUp, along.beyondUpTable, along.beyondDownTable]).toEqual([1, 2, null]);
  });

  test("is nothing for a column that the answer does not have", () => {
    expect(columnPath(model, 999)).toBeNull();
  });
});

describe("a colouring", () => {
  const answer = shopLineage({ owners: [{ owner: ownerRef(), tableIds: [1, 3] }] });
  const model = toLineageModel(answer);
  const edges = (by: ColourBy) =>
    Object.fromEntries(
      toLineageEdges(model, inARow(model), { ...NOTHING, colouring: colouringOf(model, by) }).map((edge) => [edge.id, edge]),
    );

  test("by what happens to the data gives each line its class, stroke, dash and arrow", () => {
    const drawn = edges("transformation");
    expect(drawn["c:11:31"]!.className).toBe("lineage-t-copy");
    expect(drawn["c:11:31"]!.style?.stroke).toBe(TRANSFORMATION_STYLE.COPY.stroke);
    expect(drawn["c:11:31"]!.style?.strokeDasharray).toBeUndefined();
    expect(drawn["c:11:31"]!.markerEnd).toMatchObject({ color: TRANSFORMATION_STYLE.COPY.stroke });
    expect(drawn["c:22:33"]!.className).toBe("lineage-t-aggregated");
    expect(drawn["c:22:33"]!.style?.strokeDasharray).toBe("2 3");
    expect(drawn["c:21:31"]!.className).toBe("lineage-t-none");
  });

  test("by owner takes the colour of the table a line leaves and keeps the dash", () => {
    const drawn = edges("owner");
    const stroke = colouringOf(model, "owner").owners!.leading[0]!.stroke;
    expect(drawn["c:11:31"]!.style).toMatchObject({ stroke, strokeDasharray: "8 4" });
    expect(drawn["c:22:33"]!.style).toMatchObject({ stroke: NEUTRAL_STROKE, strokeDasharray: "8 4" });
    expect(drawn["c:32:41"]!.markerEnd).toMatchObject({ color: stroke });
  });

  test("adds its class to what says that a line is chosen", () => {
    const drawn = toLineageEdges(model, inARow(model), {
      ...NOTHING,
      selection: { kind: "pair", flow: "1:3", pair: "11:31" },
      colouring: colouringOf(model, "transformation"),
    });
    expect(drawn.find((edge) => edge.id === "c:11:31")?.className).toBe("lineage-chosen lineage-t-copy");
  });

  test("changes no size: boxes and the places their lines end are the same", () => {
    const nodes = toLineageNodes(model, {}, { ...NOTHING, colouring: colouringOf(model, "owner") }, CLOSED);
    const plain = toLineageNodes(model, {}, NOTHING, CLOSED);
    expect(nodes.map((node) => [node.data.height, node.data.handles])).toEqual(plain.map((node) => [node.data.height, node.data.handles]));
    expect(nodes[0]!.data.owner?.name).toBe("Payments squad");
    expect(plain[0]!.data.owner).toBeNull();
  });
});

describe("a classification", () => {
  const classifications = [{ classification: classificationRef(), tableIds: [], columnIds: [12, 22], toCheck: [{ fromId: 12, toId: 32 }], exempt: [] }];
  const model = toLineageModel(shopLineage({ classifications }));
  const view = { ...NOTHING, colouring: colouringOf(model, "classification", "gdpr") };

  test("draws what is to check dotted with its sign, what carries solid and the rest gray", () => {
    const drawn = Object.fromEntries(toLineageEdges(model, inARow(model), view).map((edge) => [edge.id, edge]));
    expect([drawn["c:12:32"]!.className, drawn["c:12:32"]!.label, drawn["c:12:32"]!.style?.strokeDasharray]).toEqual(["lineage-check", "!", "2 4"]);
    expect([drawn["c:22:33"]!.className, drawn["c:22:33"]!.label]).toEqual(["lineage-carries", undefined]);
    expect(drawn["c:22:33"]!.style?.strokeDasharray).toBeUndefined();
    expect(drawn["c:12:32"]!.markerEnd).toMatchObject({ color: "var(--lineage-mark)" });
    expect(drawn["c:11:31"]!.style).toMatchObject({ stroke: NEUTRAL_STROKE, strokeDasharray: "8 4" });
  });

  test("marks the rows and the boxes", () => {
    const nodes = toLineageNodes(model, {}, view, CLOSED);
    expect(nodes[0]!.data.rows.map((row) => row.mark)).toEqual([null, "carries"]);
    expect(nodes[2]!.data.rows.map((row) => row.mark)).toEqual([null, "check", null]);
    expect(nodes[2]!.data.marked).toMatchObject({ checks: 1 });
  });

  test("counts on the header a result that is behind the 'more' row", () => {
    const toCheck = Array.from({ length: 12 }, (_, i) => ({ fromId: 100 + i, toId: 200 + i }));
    const long = wide(12, { classifications: [{ classification: classificationRef(), tableIds: [1], columnIds: [], toCheck, exempt: [] }] });
    const answer = toLineageModel(long);
    const [, result] = toLineageNodes(answer, {}, { ...NOTHING, colouring: colouringOf(answer, "classification", "gdpr") }, CLOSED);
    expect(result!.data.rows).toHaveLength(LINEAGE_ROWS);
    expect(result!.data.marked).toMatchObject({ checks: 12 });
    const lines = edgesOf(answer).length;
    const merged = toLineageEdges(answer, inARow(answer), { ...NOTHING, colouring: colouringOf(answer, "classification", "gdpr") }).filter(
      (edge) => edge.id.startsWith("m:"),
    );
    expect(lines).toBeGreaterThan(0);
    expect(merged.map((edge) => [edge.className, edge.label])).toEqual([["lineage-check", "! ×2"]]);
  });
});

describe("tables opened one by one", () => {
  const shop = shopLineage();
  /** The focus on `order_totals`, which has one result more than is shown, and `order_items` one source more. */
  const answer = {
    ...shop,
    focusId: 3,
    tables: shop.tables.map((table) => {
      if (table.id === 2) return { ...table, derivedFrom: 1 };
      return table.id === 3 ? { ...table, feeds: 2 } : table;
    }),
  };
  const model = toLineageModel(answer);

  test("how much of each side of a table is not shown", () => {
    expect(hiddenAt(model, 3)).toEqual({ upstream: 0, downstream: 1 });
    expect(hiddenAt(model, 2)).toEqual({ upstream: 1, downstream: 0 });
    expect(hiddenAt(model, 99)).toEqual({ upstream: 0, downstream: 0 });
  });

  test("a side with something hidden can be shown, one that was opened hidden, and nothing else", () => {
    expect(openingOf(model, CLOSED, 3, "downstream", 1)).toEqual({ hidden: 1, state: "show" });
    expect(openingOf(model, CLOSED, 3, "upstream", 0)).toBeNull();
    // Opened: it can be hidden, also with nothing left hidden.
    expect(openingOf(model, { upstream: [], downstream: [3] }, 3, "downstream", 0)).toEqual({ hidden: 0, state: "hide" });
  });

  test("nothing is opened without a focus, nor while the answer is cut, but what is open can still be hidden", () => {
    const overview = toLineageModel({ ...answer, focusId: null });
    expect(openingOf(overview, CLOSED, 3, "downstream", 1)).toBeNull();
    const cut = toLineageModel({ ...answer, truncated: true });
    expect(openingOf(cut, CLOSED, 3, "downstream", 1)).toEqual({ hidden: 1, state: "full" });
    expect(openingOf(cut, { upstream: [], downstream: [3] }, 3, "downstream", 1)).toMatchObject({ state: "hide" });
  });

  test("ten tables of a side that are on screen is the most", () => {
    const tables = Array.from({ length: 12 }, (_, i) => lineageTable({ id: i + 1, name: `t${i}`, feeds: 1 }));
    const wideModel = toLineageModel(lineage({ tables, focusId: 1 }));
    const ten = Array.from({ length: 10 }, (_, i) => i + 1);
    expect(openingOf(wideModel, { upstream: [], downstream: ten }, 11, "downstream", 1)).toEqual({ hidden: 1, state: "bound" });
    // The other side has a bound of its own.
    expect(openingOf(wideModel, { upstream: [], downstream: ten }, 11, "upstream", 1)).toMatchObject({ state: "show" });
    // An id that is no table of the picture does not count.
    const nine = { upstream: [], downstream: [...ten.slice(1), 99] };
    expect(openingOf(wideModel, nine, 11, "downstream", 1)).toMatchObject({ state: "show" });
  });

  test("toggling adds at the end or takes out, and drops what is not on the picture", () => {
    const opened = { upstream: [99, 2], downstream: [1, 98] };
    expect(withToggled(opened, model, 3, "downstream")).toEqual({ upstream: [2], downstream: [1, 3] });
    expect(withToggled(opened, model, 1, "downstream")).toEqual({ upstream: [2], downstream: [] });
    expect(withToggled(opened, model, 2, "upstream")).toEqual({ upstream: [], downstream: [1] });
    // Tables, not openings: one opened on both sides is one.
    expect(openedCount(opened, model)).toBe(2);
    expect(openedCount({ upstream: [2], downstream: [2] }, model)).toBe(1);
    expect(openedCount(CLOSED, model)).toBe(0);
    // With no picture to ask, all that the lists name.
    expect(openedCount(opened)).toBe(4);
    expect(openedCount({ upstream: [99], downstream: [99] })).toBe(1);
  });

  test("a box says which of its marks can be pressed, and what a press does", () => {
    const [orders, items, totals] = toLineageNodes(model, {}, NOTHING, { upstream: [2], downstream: [] });
    expect([orders!.data.openSources, orders!.data.openResults]).toEqual([null, null]);
    expect([items!.data.openSources, items!.data.openResults]).toEqual(["hide", null]);
    expect([totals!.data.openSources, totals!.data.openResults]).toEqual([null, "show"]);
    const [, , cut] = toLineageNodes(toLineageModel({ ...answer, truncated: true }), {}, NOTHING, CLOSED);
    expect([cut!.data.hiddenResults, cut!.data.openResults]).toEqual([1, null]);
  });
});

describe("the view after a side was opened or hidden", () => {
  const size = { width: 800, height: 600 };
  /** Half size: the screen shows 1600 by 1200 of the layout, from (100, 200). */
  const viewport = { x: -50, y: -100, zoom: 0.5 };
  const was = { x: 500, y: 600 };
  const now = { x: 800, y: 500 };

  test("the table stays where it was on the screen when what was added is in sight", () => {
    const group = { x: 800, y: 500, width: 660, height: 100 };
    expect(viewAfterToggle(viewport, size, was, now, group)).toEqual({ viewport: { x: -200, y: -50, zoom: 0.5 } });
    // Where the table was on the screen is where it is.
    expect(was.x * 0.5 - 50).toBe(now.x * 0.5 - 200);
    expect(was.y * 0.5 - 100).toBe(now.y * 0.5 - 50);
  });

  test("the view widens to hold both what was in sight and what was added outside it", () => {
    const group = { x: 800, y: 500, width: 2000, height: 100 };
    // In sight: from (400, 100), 1600 by 1200. The group, with its room of 48, ends at 2848.
    expect(viewAfterToggle(viewport, size, was, now, group)).toEqual({ bounds: { x: 400, y: 100, width: 2448, height: 1200 } });
  });

  test("a table that was out of sight is brought in", () => {
    // It stood far to the right of what the screen showed.
    const out = { x: 5000, y: 600 };
    const group = { x: 800, y: 500, width: 260, height: 80 };
    expect(viewAfterToggle(viewport, size, out, now, group)).toEqual({ bounds: { x: -4100, y: 100, width: 5208, height: 1200 } });
  });

  test("a hiding, which adds nothing, holds the table", () => {
    const group = { x: 500, y: 600, width: 260, height: 80 };
    expect(viewAfterToggle(viewport, size, was, was, group)).toEqual({ viewport });
  });

  test("two layouts are one picture when they have the same tables in the same places", () => {
    const model = toLineageModel(shopLineage());
    const drawn = (positions: GraphPositions) => ({ model, positions, expanded: NONE });
    const before = drawn({ "3": { x: 10, y: 20 }, "4": { x: 500, y: 0 } });
    expect(samePicture(before, drawn({ "4": { x: 500, y: 0 }, "3": { x: 10, y: 20 } }))).toBe(true);
    // Moved across, moved down, one more, one fewer, one in the place of another.
    expect(samePicture(before, drawn({ "3": { x: 11, y: 20 }, "4": { x: 500, y: 0 } }))).toBe(false);
    expect(samePicture(before, drawn({ "3": { x: 10, y: 20 }, "4": { x: 500, y: 1 } }))).toBe(false);
    expect(samePicture(before, drawn({ ...before.positions, "5": { x: 900, y: 0 } }))).toBe(false);
    expect(samePicture(before, drawn({ "3": { x: 10, y: 20 } }))).toBe(false);
    expect(samePicture(before, drawn({ "3": { x: 10, y: 20 }, "5": { x: 500, y: 0 } }))).toBe(false);
  });

  test("what has to be held is the pressed table with every table the new answer added", () => {
    const shop = shopLineage();
    const before = { model: toLineageModel({ ...shop, tables: shop.tables.slice(0, 3) }), positions: { "3": { x: 10, y: 20 } }, expanded: NONE };
    const after = { model: toLineageModel(shop), positions: { "3": { x: 100, y: 50 }, "4": { x: 500, y: 0 } }, expanded: NONE };
    const added = shapeOf(after.model, after.model.tables.get(4)!, NONE).height;
    const pressed = shapeOf(after.model, after.model.tables.get(3)!, NONE).height;
    expect(toggledBoxes(before, after, 3)).toEqual({
      was: { x: 10, y: 20 },
      now: { x: 100, y: 50 },
      group: { x: 100, y: 0, width: 400 + LINEAGE_NODE_WIDTH, height: Math.max(added, 50 + pressed) },
    });
    // A table that one of the two pictures does not have holds nothing.
    expect(toggledBoxes(before, after, 4)).toBeNull();
    expect(toggledBoxes(after, before, 4)).toBeNull();
  });
});
