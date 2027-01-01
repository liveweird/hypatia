import { describe, expect, test } from "vitest";
import { graph, graphEdge, graphNode } from "../test/graphFixtures";
import { boundaryFrames, flowDirection, pictureBounds, toFlowEdges, toFlowNodes, toLayoutRequest, toSuggestedEdges } from "./catalogGraph";
import { GRAPH_NODE_HEIGHT, GRAPH_NODE_WIDTH, LARGE_GRAPH_NODES, layoutPositions } from "./graphLayout";

const two = graph();
const positions = { "10": { x: 0, y: 0 }, "11": { x: 300, y: 100 } };

describe("flowDirection", () => {
  test("a reference points from the referencing to the referenced asset", () => {
    expect(flowDirection(graphEdge({ kind: "REFERENCES", sourceId: 1, targetId: 2 }))).toEqual({ source: 1, target: 2 });
  });

  test("lineage points the way the data flows, from the target to the source that is derived from it", () => {
    expect(flowDirection(graphEdge({ kind: "DERIVED_FROM", sourceId: 1, targetId: 2 }))).toEqual({ source: 2, target: 1 });
  });
});

describe("toFlowEdges", () => {
  test("each kind has its own line style, and only the duplicate has no arrow", () => {
    const edges = toFlowEdges(
      graph({
        edges: [
          graphEdge({ kind: "REFERENCES", sourceId: 10, targetId: 11 }),
          graphEdge({ kind: "DERIVED_FROM", sourceId: 10, targetId: 11 }),
          graphEdge({ kind: "DUPLICATES", sourceId: 10, targetId: 11 }),
        ],
      }),
    );
    const [references, lineage, duplicates] = edges;
    expect(references.style?.strokeDasharray).toBeUndefined();
    expect(references.markerEnd).toBeDefined();
    expect(lineage.style?.strokeDasharray).toBe("8 4");
    expect(lineage.markerEnd).toBeDefined();
    expect(lineage.source).toBe("11");
    expect(duplicates.style?.strokeDasharray).toBe("2 4");
    expect(duplicates.markerEnd).toBeUndefined();
    expect(new Set(edges.map((e) => e.style?.stroke)).size).toBe(3);
  });

  test("an aggregated edge shows its count, a single link its first label", () => {
    const [aggregated, single, bare] = toFlowEdges(
      graph({
        edges: [
          graphEdge({ count: 4, labels: ["a → b"] }),
          graphEdge({ sourceId: 11, targetId: 10, labels: ["customer_id → id"] }),
          graphEdge({ sourceId: 10, targetId: 10 }),
        ],
      }),
    );
    expect(aggregated.label).toBe("×4");
    expect(single.label).toBe("customer_id → id");
    expect(bare.label).toBeUndefined();
  });
});

describe("toFlowNodes", () => {
  test("marks the selected and the focused node and positions each by id", () => {
    const nodes = toFlowNodes(two, positions, 11, 10);
    expect(nodes.map((n) => [n.id, n.position, n.data.selected, n.data.focused])).toEqual([
      ["10", { x: 0, y: 0 }, false, true],
      ["11", { x: 300, y: 100 }, true, false],
    ]);
  });

  test("brings the size and the ends of the edges along, so that React Flow never hides a node to measure it", () => {
    for (const node of toFlowNodes(two, positions, null, undefined)) {
      expect(node.measured).toEqual({ width: GRAPH_NODE_WIDTH, height: GRAPH_NODE_HEIGHT });
      const middles = node.handles?.map((h) => [h.type, h.position, h.x + (h.width ?? 0) / 2, h.y + (h.height ?? 0) / 2]);
      expect(middles).toEqual([
        ["target", "left", 0, GRAPH_NODE_HEIGHT / 2],
        ["source", "right", GRAPH_NODE_WIDTH, GRAPH_NODE_HEIGHT / 2],
      ]);
    }
  });

  test("leaves the measuring to React Flow on a canvas that mounts only what is in view", () => {
    const large = graph({ nodes: Array.from({ length: LARGE_GRAPH_NODES + 1 }, (_, i) => graphNode({ id: i + 1 })), edges: [] });
    const [first] = toFlowNodes(large, {}, null, undefined);
    expect([first.measured, first.handles]).toEqual([undefined, undefined]);
  });
});

describe("toLayoutRequest", () => {
  test("clusters tables by schema, and schemas by database when several databases are shown", () => {
    const request = toLayoutRequest(
      graph({
        nodes: [
          graphNode({ id: 10, schemaId: 5 }),
          graphNode({ id: 11, schemaId: 6, schemaName: "audit" }),
          graphNode({ id: 12, databaseId: 2, databaseName: "crm", schemaId: 8, schemaName: "public" }),
        ],
      }),
      false,
    );
    expect(request.nodes.map((n) => n.cluster)).toEqual(["schema:5", "schema:6", "schema:8"]);
    expect(request.clusters).toEqual([
      { key: "schema:5", parent: "database:1" },
      { key: "database:1", parent: undefined },
      { key: "schema:6", parent: "database:1" },
      { key: "schema:8", parent: "database:2" },
      { key: "database:2", parent: undefined },
    ]);
  });

  test("a boundary around every node is no cluster: it groups nothing", () => {
    const request = toLayoutRequest(two, false);
    expect(request.nodes.map((n) => n.cluster)).toEqual([undefined, undefined]);
    expect(request.clusters).toEqual([]);
  });

  test("schema nodes cluster by database", () => {
    const schemas = graph({
      level: "SCHEMA",
      nodes: [
        graphNode({ id: 1, kind: "SCHEMA", schemaId: null }),
        graphNode({ id: 2, kind: "SCHEMA", schemaId: null, databaseId: 2, databaseName: "crm" }),
      ],
    });
    expect(toLayoutRequest(schemas, false).nodes.map((n) => n.cluster)).toEqual(["database:1", "database:2"]);
  });

  test("columns cluster by table inside the schema", () => {
    const request = toLayoutRequest(
      graph({
        level: "COLUMN",
        nodes: [
          graphNode({ id: 20, kind: "COLUMN", tableId: 10, tableName: "invoices" }),
          graphNode({ id: 21, kind: "COLUMN", tableId: 11, tableName: "customers" }),
          graphNode({ id: 22, kind: "COLUMN", tableId: 12, tableName: "events", schemaId: 6, schemaName: "audit" }),
        ],
      }),
      false,
    );
    expect(request.nodes.map((n) => n.cluster)).toEqual(["table:10", "table:11", "table:12"]);
    expect(request.clusters).toEqual([
      { key: "table:10", parent: "schema:5" },
      { key: "schema:5", parent: undefined },
      { key: "table:11", parent: "schema:5" },
      { key: "table:12", parent: "schema:6" },
      { key: "schema:6", parent: undefined },
    ]);
  });

  test("an edge is laid out the way it is drawn", () => {
    const request = toLayoutRequest(graph({ edges: [graphEdge({ kind: "DERIVED_FROM", sourceId: 10, targetId: 11 })] }), false);
    expect(request.edges).toEqual([{ sourceId: "11", targetId: "10" }]);
  });
});

describe("boundaryFrames", () => {
  test("a schema frame encloses its nodes with room for its label above, and the database frame encloses that", () => {
    const [database, schema, ...rest] = boundaryFrames(two, positions);
    expect(rest).toEqual([]);
    expect(schema).toEqual({
      key: "schema:5",
      kind: "schema",
      label: "public",
      x: -16,
      y: -32,
      width: 300 + GRAPH_NODE_WIDTH + 32,
      height: 100 + GRAPH_NODE_HEIGHT + 48,
    });
    expect(database).toMatchObject({ kind: "database", label: "billing", x: -32, y: -64, width: schema.width + 32 });
    expect(pictureBounds([database, schema])).toEqual({
      x: database.x,
      y: database.y,
      width: database.width,
      height: database.height,
    });
  });

  test("columns are framed by their table, inside the schema and the database", () => {
    const columns = graph({
      level: "COLUMN",
      nodes: [
        graphNode({ id: 10, kind: "COLUMN", tableId: 1, tableName: "invoices" }),
        graphNode({ id: 11, kind: "COLUMN", tableId: 2, tableName: "customers" }),
      ],
    });
    expect(boundaryFrames(columns, positions).map((f) => [f.kind, f.label])).toEqual([
      ["database", "billing"],
      ["schema", "public"],
      ["table", "invoices"],
      ["table", "customers"],
    ]);
  });

  test("several databases are each framed around their own schemas, outermost first", () => {
    const many = graph({
      nodes: [graphNode({ id: 10 }), graphNode({ id: 11, databaseId: 2, databaseName: "crm", schemaId: 8 })],
    });
    const frames = boundaryFrames(many, positions);
    expect(frames.map((f) => [f.kind, f.label])).toEqual([
      ["database", "billing"],
      ["database", "crm"],
      ["schema", "public"],
      ["schema", "public"],
    ]);
    const billing = frames[0];
    const schema = frames.find((f) => f.key === "schema:5")!;
    expect(billing.x).toBeLessThan(schema.x);
    expect(billing.y).toBeLessThan(schema.y);
    expect(billing.x + billing.width).toBeGreaterThan(schema.x + schema.width);
  });

  test("at level SCHEMA the nodes are the schemas themselves: databases frame them, nothing frames a schema", () => {
    const schemas = graph({
      level: "SCHEMA",
      nodes: [
        graphNode({ id: 10, kind: "SCHEMA", schemaId: null }),
        graphNode({ id: 11, kind: "SCHEMA", schemaId: null, databaseId: 2, databaseName: "crm" }),
      ],
    });
    expect(boundaryFrames(schemas, positions).map((f) => [f.kind, f.label])).toEqual([
      ["database", "billing"],
      ["database", "crm"],
    ]);
  });

  test("a schema-less engine's tables are framed by their database alone", () => {
    const redis = graph({
      nodes: [
        graphNode({ id: 10, schemaId: null, schemaName: null }),
        graphNode({ id: 11, schemaId: null, schemaName: null, databaseId: 2, databaseName: "cache" }),
      ],
    });
    expect(boundaryFrames(redis, positions).map((f) => [f.kind, f.label])).toEqual([
      ["database", "billing"],
      ["database", "cache"],
    ]);
  });
});

describe("toSuggestedEdges", () => {
  const shown = graph({ nodes: [graphNode({ id: 10 }), graphNode({ id: 11 })], edges: [graphEdge({ sourceId: 10, targetId: 11 })] });
  const lines = [
    { sourceId: 10, targetId: 11, kind: "REFERENCES" as const, action: "REMOVE" as const, count: 2 },
    { sourceId: 10, targetId: 11, kind: "DERIVED_FROM" as const, action: "ADD" as const, count: 1 },
    { sourceId: 10, targetId: 99, kind: "REFERENCES" as const, action: "ADD" as const, count: 5 },
  ];

  test("a suggested line wins the pointer where it lies on a confirmed one: drawn above it and with a wider hit area", () => {
    const confirmed = toFlowEdges(shown);
    const { under, over } = toSuggestedEdges(shown, lines);
    for (const edge of [...under, ...over]) {
      for (const own of confirmed) {
        expect(edge.zIndex ?? 0, `${edge.id} above ${own.id}`).toBeGreaterThan(own.zIndex ?? 0);
        expect(edge.interactionWidth ?? 0, `${edge.id} is as easy to hit as ${own.id}`).toBeGreaterThanOrEqual(own.interactionWidth ?? 20);
      }
    }
  });

  test("a removal is drawn before an addition, a line to a node that is not shown is left out, and the ends are the line's", () => {
    const { under, over } = toSuggestedEdges(shown, lines);
    expect(under.map((edge) => edge.id)).toEqual(["suggested:REFERENCES:REMOVE:10:11"]);
    expect(over.map((edge) => edge.id)).toEqual(["suggested:DERIVED_FROM:ADD:10:11"]);
    // Lineage is drawn the way the data flows: from the target to the source.
    expect(over[0]).toMatchObject({ source: "11", target: "10", label: "+1" });
    expect(under[0]).toMatchObject({ source: "10", target: "11", label: "\u22122" });
  });
});

describe("toLayoutRequest with kept positions", () => {
  const three = graph({
    nodes: [graphNode({ id: 10 }), graphNode({ id: 11 }), graphNode({ id: 12, schemaId: 6, schemaName: "audit" })],
    edges: [
      graphEdge({ sourceId: 10, targetId: 11 }),
      graphEdge({ sourceId: 11, targetId: 12, kind: "DERIVED_FROM" }),
      graphEdge({ sourceId: 10, targetId: 12 }),
    ],
  });

  test("leaves out a kept box and every edge with a kept end, whichever end", () => {
    const request = toLayoutRequest(three, false, new Set([11]));
    expect(request.nodes.map((node) => node.id)).toEqual(["10", "12"]);
    expect(request.edges).toEqual([{ sourceId: "10", targetId: "12" }]);
    // dagre invents no box for an end it was not given.
    expect(Object.keys(layoutPositions(request))).toEqual(["10", "12"]);
  });

  test("counts a boundary around everything over the boxes that remain", () => {
    expect(toLayoutRequest(three, false).nodes.map((node) => node.cluster)).toEqual(["schema:5", "schema:5", "schema:6"]);
    // Both that remain are in one schema, so it groups nothing.
    expect(toLayoutRequest(three, false, new Set([12])).nodes.map((node) => node.cluster)).toEqual([undefined, undefined]);
  });

  test("is today's when nothing shown is kept", () => {
    expect(toLayoutRequest(three, false, new Set([99]))).toEqual(toLayoutRequest(three, false));
  });

  test("is empty when everything is kept, which the layout takes", () => {
    const request = toLayoutRequest(three, false, new Set([10, 11, 12]));
    expect([request.nodes, request.edges, request.clusters]).toEqual([[], [], []]);
    expect(layoutPositions(request)).toEqual({});
  });
});
