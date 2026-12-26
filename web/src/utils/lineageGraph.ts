// Shaping the lineage for the canvas: the model of an answer, which lines stand for which links, the size of every box with the
// places its lines end, and the path of one column. Pure; the layout itself is `graphLayout.ts`.

import type { Edge, Node, Viewport } from "@xyflow/react";
import { MarkerType, Position } from "@xyflow/react";
import type { Lineage, LineageColumn, LineageLink, LineageTable } from "../api/lineage";
import { framesAround, union, type GraphFrame, type Rect } from "./catalogGraph";
import { isVirtualized, layoutOptions, type GraphPositions, type LayoutRequest } from "./graphLayout";
import { LINEAGE_MAX_OPENED } from "./limits";
import { columnMark, lineColouring, nodeColouring, type Colouring, type NodeColouring } from "./lineageColours";

export const LINEAGE_NODE_WIDTH = 260;
export const LINEAGE_HEADER_HEIGHT = 56;
export const LINEAGE_ROW_HEIGHT = 24;
/** How many columns of a table are drawn until somebody asks for all of them. */
export const LINEAGE_ROWS = 10;
/** Above this many tables on screen they are boxes: rows and column lines would be neither readable nor light. */
export const LINEAGE_DETAIL_TABLES = 60;

/** One column feeding another: one stored link, or two (one the database declares, one somebody entered). */
export type ColumnPair = {
  id: string;
  fromId: number;
  toId: number;
  fromTableId: number;
  toTableId: number;
  links: LineageLink[];
};

/** Data flowing from one table to another (or from a column of a table to another of it), with the links that say so. */
export type Flow = {
  id: string;
  fromId: number;
  toId: number;
  tableLinks: LineageLink[];
  pairs: ColumnPair[];
  /** How many links between columns there are, loaded or not. */
  columnLinks: number;
  /** Every one of them is loaded. */
  complete: boolean;
};

export type LineageModel = {
  lineage: Lineage;
  tables: Map<number, LineageTable>;
  flows: Map<string, Flow>;
  /** Every column that is listed, with the table it is of. */
  columns: Map<number, { column: LineageColumn; tableId: number }>;
  /** Columns are drawn: there are few enough tables on screen. */
  detail: boolean;
};

/** What the panel is about: a table, the flow between two, or one column feeding another. */
export type LineageSelection =
  | { kind: "table"; tableId: number }
  | { kind: "flow"; flow: string }
  | { kind: "pair"; flow: string; pair: string };

export type LineageSide = "upstream" | "downstream";

const flowId = (fromId: number, toId: number) => `${fromId}:${toId}`;
const pairId = (fromId: number, toId: number) => `${fromId}:${toId}`;

export function toLineageModel(lineage: Lineage): LineageModel {
  const tables = new Map(lineage.tables.map((table) => [table.id, table]));
  const columns = new Map(lineage.tables.flatMap((table) => table.columns.map((column) => [column.id, { column, tableId: table.id }] as const)));
  const flows = new Map<string, Flow>(
    lineage.flows.map((flow) => {
      const id = flowId(flow.fromId, flow.toId);
      return [id, { id, fromId: flow.fromId, toId: flow.toId, tableLinks: [], pairs: [], columnLinks: flow.columnLinks, complete: false }];
    }),
  );
  const pairs = new Map<string, ColumnPair>();
  for (const link of lineage.links) {
    const flow = flows.get(flowId(link.fromTableId, link.toTableId));
    if (!flow) continue;
    // A table stands for itself as its own table; a link joins two tables or two columns.
    if (link.fromId === link.fromTableId) {
      flow.tableLinks.push(link);
      continue;
    }
    const id = pairId(link.fromId, link.toId);
    let pair = pairs.get(id);
    if (!pair) {
      pair = { id, fromId: link.fromId, toId: link.toId, fromTableId: link.fromTableId, toTableId: link.toTableId, links: [] };
      pairs.set(id, pair);
      flow.pairs.push(pair);
    }
    pair.links.push(link);
  }
  for (const flow of flows.values()) flow.complete = loadedColumnLinks(flow) === flow.columnLinks;
  return { lineage, tables, flows, columns, detail: tables.size <= LINEAGE_DETAIL_TABLES };
}

export function loadedColumnLinks(flow: Flow): number {
  return flow.pairs.reduce((sum, pair) => sum + pair.links.length, 0);
}

/** `database.schema`, without the level an engine lacks. */
export const placeOf = (table: LineageTable) => [table.databaseName, table.schemaName].filter(Boolean).join(".");

/** `database.schema.table`: what the side list is searched by. */
export const qualifiedName = (table: LineageTable) => `${placeOf(table)}.${table.name}`;

/** What a table is called in a sentence or a list: its name, and its whole path where two of those on screen share one. */
export function tableLabels(model: LineageModel): Map<number, string> {
  const uses = new Map<string, number>();
  for (const table of model.tables.values()) uses.set(table.name, (uses.get(table.name) ?? 0) + 1);
  return new Map([...model.tables.values()].map((table) => [table.id, uses.get(table.name) === 1 ? table.name : qualifiedName(table)]));
}

/** A column with its table, as `orders.id`. */
export function columnLabel(model: LineageModel, columnId: number, labels: ReadonlyMap<number, string>): string {
  const found = model.columns.get(columnId);
  return found ? `${labels.get(found.tableId)}.${found.column.name}` : String(columnId);
}

/** Where flows start and where they end, among the tables of the answer, by name. */
export function endpoints(model: LineageModel): { starts: LineageTable[]; ends: LineageTable[] } {
  const byName = [...model.tables.values()].sort((a, b) => qualifiedName(a).localeCompare(qualifiedName(b)));
  return {
    starts: byName.filter((table) => table.derivedFrom === 0 && table.feeds > 0),
    ends: byName.filter((table) => table.derivedFrom > 0 && table.feeds === 0),
  };
}

/** For each table, the other tables on screen at one end of its flows: its sources, or its results. */
function neighbours(model: LineageModel, side: LineageSide): Map<number, Set<number>> {
  const found = new Map<number, Set<number>>();
  for (const flow of model.flows.values()) {
    if (flow.fromId === flow.toId) continue;
    const [of, other] = side === "upstream" ? [flow.toId, flow.fromId] : [flow.fromId, flow.toId];
    const set = found.get(of) ?? new Set<number>();
    set.add(other);
    found.set(of, set);
  }
  return found;
}

/** How many of a table's sources (or results) the whole catalog knows and the picture does not show. */
function hiddenBeside(table: LineageTable, side: LineageSide, shown: ReadonlyMap<number, Set<number>>): number {
  const total = side === "upstream" ? table.derivedFrom : table.feeds;
  return Math.max(0, total - (shown.get(table.id)?.size ?? 0));
}

/**
 * Whether one more step on a side of the focus could bring anything: a table on that side (the focus, and what its flows lead to
 * that way) has a source (or a result) that is not on screen.
 */
export function sideHasMore(model: LineageModel, side: LineageSide): boolean {
  const { focusId } = model.lineage;
  if (focusId === null) return false;
  const shown = neighbours(model, side);
  const reached = new Set([focusId]);
  // A set that grows while it is walked: what is added is visited too, once.
  for (const id of reached) {
    const table = model.tables.get(id);
    if (table && hiddenBeside(table, side, shown) > 0) return true;
    for (const next of shown.get(id) ?? []) reached.add(next);
  }
  return false;
}

/** How many of a table's sources and results the picture does not show. */
export function hiddenAt(model: LineageModel, tableId: number): Record<LineageSide, number> {
  const table = model.tables.get(tableId);
  const at = (side: LineageSide) => (table ? hiddenBeside(table, side, neighbours(model, side)) : 0);
  return { upstream: at("upstream"), downstream: at("downstream") };
}

/** The tables opened one by one, for each side, by id, in the order of opening: the two lists of the address. */
export type Opened = Readonly<Record<LineageSide, readonly number[]>>;

const onScreen = (model: LineageModel, ids: readonly number[]) => ids.filter((id) => model.tables.has(id));

/**
 * How many tables were opened, on one side or both: those on the picture of `model`, and all that the lists name where there is no
 * picture to ask.
 */
export function openedCount(opened: Opened, model?: LineageModel): number {
  const ids = [...new Set([...opened.upstream, ...opened.downstream])];
  return model ? onScreen(model, ids).length : ids.length;
}

/**
 * What can be done about one side of a table: show what is hidden there, hide what was shown from it, or neither, because the
 * answer is cut at its limit ("full") or the most tables of a side are open ("bound").
 */
export type Opening = { hidden: number; state: "show" | "hide" | "full" | "bound" };

/** Null where there is nothing to do: nothing hidden, or no focus to open around. [hidden]: how many the picture does not show. */
export function openingOf(model: LineageModel, opened: Opened, tableId: number, side: LineageSide, hidden: number): Opening | null {
  if (opened[side].includes(tableId)) return { hidden, state: "hide" };
  if (model.lineage.focusId === null || hidden === 0) return null;
  if (model.lineage.truncated) return { hidden, state: "full" };
  if (onScreen(model, opened[side]).length >= LINEAGE_MAX_OPENED) return { hidden, state: "bound" };
  return { hidden, state: "show" };
}

/** The lists after a table's side was opened or hidden. What is no table of the picture is dropped on the way. */
export function withToggled(opened: Opened, model: LineageModel, tableId: number, side: LineageSide): Record<LineageSide, number[]> {
  const next = { upstream: onScreen(model, opened.upstream), downstream: onScreen(model, opened.downstream) };
  next[side] = next[side].includes(tableId) ? next[side].filter((id) => id !== tableId) : [...next[side], tableId];
  return next;
}

export type ColumnPath = {
  columnId: number;
  /** The picked column, what it comes from and what it feeds. */
  columns: Set<number>;
  pairs: Set<string>;
  /** How many columns it comes from, and how many it feeds, as far as the picture shows. */
  up: number;
  down: number;
  /** How many links of the path's columns towards sources (results) the picture does not show. */
  beyondUp: number;
  beyondDown: number;
  /** The table of the path's column nearest the picked one that has such a link; null where none has. */
  beyondUpTable: number | null;
  beyondDownTable: number | null;
};

type Step = { other: number; pair: string };

/** The columns one walk reaches from a column, the column itself not among them, and the pairs it goes through. A cycle ends. */
function walk(start: number, next: ReadonlyMap<number, Step[]>): { columns: Set<number>; pairs: Set<string> } {
  const seen = new Set([start]);
  const pairs = new Set<string>();
  for (const id of seen) {
    for (const step of next.get(id) ?? []) {
      pairs.add(step.pair);
      seen.add(step.other);
    }
  }
  seen.delete(start);
  return { columns: seen, pairs };
}

/**
 * The whole way of one column through the picture: what it comes from and what it feeds, walked apart, so that another result of a
 * source (a sibling) is not on it. Null when the column is not in the answer.
 */
export function columnPath(model: LineageModel, columnId: number): ColumnPath | null {
  if (!model.columns.has(columnId)) return null;
  const sources = new Map<number, Step[]>();
  const results = new Map<number, Step[]>();
  const add = (map: Map<number, Step[]>, of: number, step: Step) => {
    const steps = map.get(of);
    if (steps) steps.push(step);
    else map.set(of, [step]);
  };
  for (const flow of model.flows.values()) {
    for (const pair of flow.pairs) {
      add(sources, pair.toId, { other: pair.fromId, pair: pair.id });
      add(results, pair.fromId, { other: pair.toId, pair: pair.id });
    }
  }
  const up = walk(columnId, sources);
  const down = walk(columnId, results);
  // The walks reach the nearest columns first, so the first table found is the nearest.
  const beyond = (ids: Set<number>, total: "derivedFrom" | "feeds", loaded: ReadonlyMap<number, Step[]>) => {
    let links = 0;
    let tableId: number | null = null;
    for (const id of [columnId, ...ids]) {
      const found = model.columns.get(id);
      const hidden = found ? Math.max(0, found.column[total] - (loaded.get(id)?.length ?? 0)) : 0;
      if (found && hidden > 0) tableId ??= found.tableId;
      links += hidden;
    }
    return { links, tableId };
  };
  const beyondUp = beyond(up.columns, "derivedFrom", sources);
  const beyondDown = beyond(down.columns, "feeds", results);
  return {
    columnId,
    columns: new Set([columnId, ...up.columns, ...down.columns]),
    pairs: new Set([...up.pairs, ...down.pairs]),
    up: up.columns.size,
    down: down.columns.size,
    beyondUp: beyondUp.links,
    beyondDown: beyondDown.links,
    beyondUpTable: beyondUp.tableId,
    beyondDownTable: beyondDown.tableId,
  };
}

/** What of a table's columns is drawn, and how high its box is. */
export function shapeOf(model: LineageModel, table: LineageTable, expanded: ReadonlySet<number>) {
  if (!model.detail) {
    // A box: at most one line that says how many of its columns take part.
    const rows = table.columns.length > 0 ? 1 : 0;
    return { columns: [] as LineageColumn[], toggle: null, height: LINEAGE_HEADER_HEIGHT + rows * LINEAGE_ROW_HEIGHT };
  }
  const long = table.columns.length > LINEAGE_ROWS;
  const all = expanded.has(table.id);
  const columns = long && !all ? table.columns.slice(0, LINEAGE_ROWS) : table.columns;
  const toggle: "more" | "fewer" | null = long ? (all ? "fewer" : "more") : null;
  return { columns, toggle, height: LINEAGE_HEADER_HEIGHT + (columns.length + (toggle ? 1 : 0)) * LINEAGE_ROW_HEIGHT };
}

export function toLineageLayoutRequest(model: LineageModel, expanded: ReadonlySet<number>, showAll: boolean): LayoutRequest {
  const tables = [...model.tables.values()];
  const databases = new Set(tables.map((table) => table.databaseId));
  // One database around everything groups nothing.
  const clustered = databases.size > 1;
  return {
    nodes: tables.map((table) => ({
      id: String(table.id),
      width: LINEAGE_NODE_WIDTH,
      height: shapeOf(model, table, expanded).height,
      ...(clustered ? { cluster: `database:${table.databaseId}` } : {}),
    })),
    edges: [...model.flows.values()]
      .filter((flow) => flow.fromId !== flow.toId)
      .map((flow) => ({ sourceId: String(flow.fromId), targetId: String(flow.toId) })),
    clusters: clustered ? [...databases].map((id) => ({ key: `database:${id}` })) : [],
    options: layoutOptions(tables.length, showAll),
  };
}

const HANDLE_SIZE = 6;

type LineageHandle = {
  id: string;
  type: "source" | "target";
  position: Position;
  x: number;
  y: number;
  width: number;
  height: number;
};

const handleAt = (id: string, type: "source" | "target", position: Position, centreY: number): LineageHandle => ({
  id,
  type,
  position,
  x: (position === Position.Left ? 0 : LINEAGE_NODE_WIDTH) - HANDLE_SIZE / 2,
  y: centreY - HANDLE_SIZE / 2,
  width: HANDLE_SIZE,
  height: HANDLE_SIZE,
});

/**
 * Where the lines of a box end: the header, each drawn column and the "more columns" row. The node draws its handles from this list
 * and, unless the canvas is virtualized, declares it to React Flow, so that both say the same place.
 */
function handlesOf(model: LineageModel, table: LineageTable, expanded: ReadonlySet<number>): LineageHandle[] {
  const headerY = LINEAGE_HEADER_HEIGHT / 2;
  const handles = [handleAt("in", "target", Position.Left, headerY), handleAt("out", "source", Position.Right, headerY)];
  if (!model.detail) return handles;
  const { columns, toggle } = shapeOf(model, table, expanded);
  const rowY = (index: number) => LINEAGE_HEADER_HEIGHT + index * LINEAGE_ROW_HEIGHT + LINEAGE_ROW_HEIGHT / 2;
  columns.forEach((column, index) => {
    handles.push(
      handleAt(`in:${column.id}`, "target", Position.Left, rowY(index)),
      handleAt(`out:${column.id}`, "source", Position.Right, rowY(index)),
      // A column fed by another of its own table: the line leaves on the right and comes back on the right.
      handleAt(`self:${column.id}`, "target", Position.Right, rowY(index)),
    );
  });
  if (toggle === "more") {
    handles.push(handleAt("in:more", "target", Position.Left, rowY(columns.length)), handleAt("out:more", "source", Position.Right, rowY(columns.length)));
  }
  return handles;
}

export type LineageNodeData = {
  table: LineageTable;
  height: number;
  handles: LineageHandle[];
  rows: { column: LineageColumn; lit: boolean; picked: boolean; mark: ReturnType<typeof columnMark> }[];
  toggle: "more" | "fewer" | null;
  /** How many columns the "more" row stands for. */
  hiddenColumns: number;
  /** A column of the path is behind the "more" row, or in a box that draws none. */
  restLit: boolean;
  /** A box without rows says how many columns take part; null where rows are drawn or there are none. */
  columnCount: number | null;
  /** Whether a path is lit, and whether this table is on it. */
  path: "none" | "on" | "off";
  selected: boolean;
  focused: boolean;
  hiddenSources: number;
  hiddenResults: number;
  /** What a press on the mark at that edge does; null where the mark is a plain number. */
  openSources: "show" | "hide" | null;
  openResults: "show" | "hide" | null;
} & NodeColouring;
export type LineageFlowNode = Node<LineageNodeData, "table">;

export type LineageView = {
  expanded: ReadonlySet<number>;
  path: ColumnPath | null;
  /** What the panel is about: its table is outlined, its lines are drawn heavier. */
  selection: LineageSelection | null;
  colouring: Colouring;
};

/** Whether the answer still has what a selection stands for. */
export function holdsSelection(model: LineageModel, selection: LineageSelection): boolean {
  if (selection.kind === "table") return model.tables.has(selection.tableId);
  const flow = model.flows.get(selection.flow);
  if (selection.kind === "flow" || !flow) return flow !== undefined;
  return flow.pairs.some((pair) => pair.id === selection.pair);
}

/** What a press on a mark can do: a box says no more than the number where nothing can be opened. */
function pressOf(opening: Opening | null): "show" | "hide" | null {
  return opening?.state === "show" || opening?.state === "hide" ? opening.state : null;
}

/** [opened] is no member of the view, which the lines take too and must not be drawn anew for. */
export function toLineageNodes(model: LineageModel, positions: GraphPositions, view: LineageView, opened: Opened): LineageFlowNode[] {
  const virtualized = isVirtualized(model.tables.size);
  const sources = neighbours(model, "upstream");
  const results = neighbours(model, "downstream");
  const { expanded, path, selection, colouring } = view;
  return [...model.tables.values()].map((table) => {
    const shape = shapeOf(model, table, expanded);
    const handles = handlesOf(model, table, expanded);
    const drawn = new Set(shape.columns.map((column) => column.id));
    const lit = (column: LineageColumn) => path?.columns.has(column.id) === true;
    const onPath = table.columns.some(lit);
    const hiddenSources = hiddenBeside(table, "upstream", sources);
    const hiddenResults = hiddenBeside(table, "downstream", results);
    const data: LineageNodeData = {
      table,
      height: shape.height,
      handles,
      rows: shape.columns.map((column) => ({
        column,
        lit: lit(column),
        picked: path?.columnId === column.id,
        mark: columnMark(colouring, column.id),
      })),
      toggle: shape.toggle,
      hiddenColumns: table.columns.length - shape.columns.length,
      restLit: table.columns.some((column) => !drawn.has(column.id) && lit(column)),
      columnCount: model.detail || table.columns.length === 0 ? null : table.columns.length,
      path: path === null ? "none" : onPath ? "on" : "off",
      selected: selection?.kind === "table" && selection.tableId === table.id,
      focused: model.lineage.focusId === table.id,
      hiddenSources,
      hiddenResults,
      openSources: pressOf(openingOf(model, opened, table.id, "upstream", hiddenSources)),
      openResults: pressOf(openingOf(model, opened, table.id, "downstream", hiddenResults)),
      ...nodeColouring(colouring, table),
    };
    return {
      id: String(table.id),
      type: "table",
      position: positions[String(table.id)] ?? { x: 0, y: 0 },
      data,
      draggable: false,
      connectable: false,
      // What React Flow would otherwise measure in the page, for the reason written at `catalogGraph.ts` MEASURES.
      ...(virtualized ? {} : { measured: { width: LINEAGE_NODE_WIDTH, height: shape.height }, handles }),
    };
  });
}

/** What one drawn line stands for, before it has a look. */
type Line = {
  id: string;
  fromId: number;
  toId: number;
  sourceHandle: string;
  targetHandle: string;
  label: string | undefined;
  pairs: ColumnPair[];
  select: LineageSelection;
};

const countLabel = (count: number) => (count > 0 ? `×${count}` : undefined);

/** The lines between the rows of two tables: one for each pair, those that end behind a "more" row merged and counted. */
function columnLines(flow: Flow, drawn: (columnId: number) => boolean): Line[] {
  const lines: Line[] = [];
  const merged = new Map<string, Line>();
  for (const pair of flow.pairs) {
    const from = drawn(pair.fromId);
    const to = drawn(pair.toId);
    const inside = flow.fromId === flow.toId;
    if (from && to) {
      lines.push({
        id: `c:${pair.fromId}:${pair.toId}`,
        fromId: flow.fromId,
        toId: flow.toId,
        sourceHandle: `out:${pair.fromId}`,
        targetHandle: inside ? `self:${pair.toId}` : `in:${pair.toId}`,
        label: undefined,
        pairs: [pair],
        select: { kind: "pair", flow: flow.id, pair: pair.id },
      });
      continue;
    }
    // Inside one table a line runs between drawn rows only.
    if (inside) continue;
    const sourceHandle = from ? `out:${pair.fromId}` : "out:more";
    const targetHandle = to ? `in:${pair.toId}` : "in:more";
    const id = `m:${flow.fromId}:${sourceHandle}:${flow.toId}:${targetHandle}`;
    const line = merged.get(id) ?? {
      id,
      fromId: flow.fromId,
      toId: flow.toId,
      sourceHandle,
      targetHandle,
      label: undefined,
      pairs: [],
      select: { kind: "flow", flow: flow.id },
    };
    line.pairs.push(pair);
    merged.set(id, line);
  }
  for (const line of merged.values()) line.label = countLabel(line.pairs.reduce((sum, pair) => sum + pair.links.length, 0));
  return [...lines, ...merged.values()];
}

/**
 * The drawing rule for one pair of tables: column lines only when all of its column links are loaded (and columns are drawn at all),
 * otherwise one line between the tables with the count. A table link beside column links is no line of its own.
 */
function linesOf(model: LineageModel, flow: Flow, expanded: ReadonlySet<number>): Line[] {
  if (model.detail && flow.complete && flow.columnLinks > 0) {
    const drawn = new Set(
      [flow.fromId, flow.toId].flatMap((id) => {
        const table = model.tables.get(id);
        return table ? shapeOf(model, table, expanded).columns.map((column) => column.id) : [];
      }),
    );
    return columnLines(flow, (columnId) => drawn.has(columnId));
  }
  // A flow inside one table has no line between tables to stand for it.
  if (flow.fromId === flow.toId) return [];
  return [
    {
      id: `t:${flow.fromId}:${flow.toId}`,
      fromId: flow.fromId,
      toId: flow.toId,
      sourceHandle: "out",
      targetHandle: "in",
      label: countLabel(flow.columnLinks),
      pairs: flow.pairs,
      select: { kind: "flow", flow: flow.id },
    },
  ];
}

/** The room a line that leads back keeps above the highest box it passes. */
const BACK_LINE_CLEARANCE = 40;

/** How high a line that leads back to the left has to pass; undefined for one that leads forward. */
function overYOf(model: LineageModel, line: Line, positions: GraphPositions): number | undefined {
  const from = positions[String(line.fromId)];
  const to = positions[String(line.toId)];
  if (line.fromId === line.toId || !from || !to) return undefined;
  const right = from.x + LINEAGE_NODE_WIDTH;
  if (to.x >= right + HANDLE_SIZE) return undefined;
  const between = [...model.tables.keys()]
    .map((id) => positions[String(id)])
    .filter((at) => at !== undefined && at.x <= right && at.x + LINEAGE_NODE_WIDTH >= to.x);
  return Math.min(...between.map((at) => at.y)) - BACK_LINE_CLEARANCE;
}

export type LineageEdgeData = { line: LineageSelection; overY?: number };

/**
 * How a line is drawn. The chosen one is the heaviest, over the others and never faded; while a path is lit, a line on it is heavier
 * and over the rest, one off it faded. Weight says it, so colour does not have to. An arrow grows with its line, so its size is
 * smaller where the line is heavy.
 */
function lineLook(lit: boolean | null, chosen: boolean) {
  if (chosen) return { width: 4.5, opacity: 1, className: "lineage-chosen", zIndex: 2, arrow: 11 };
  if (lit === null) return { width: 1.5, opacity: 1, className: "", zIndex: 0, arrow: 16 };
  return lit
    ? { width: 2.5, opacity: 1, className: "lineage-lit", zIndex: 1, arrow: 16 }
    : { width: 1.5, opacity: 0.2, className: "lineage-off", zIndex: 0, arrow: 16 };
}

/** Whether a line stands for what is chosen: a line of the chosen flow, or one that carries the chosen pair. */
function isChosen(selection: LineageSelection | null, flow: Flow, line: Line): boolean {
  if (selection === null || selection.kind === "table" || selection.flow !== flow.id) return false;
  return selection.kind === "flow" || line.pairs.some((pair) => pair.id === selection.pair);
}

export function toLineageEdges(model: LineageModel, positions: GraphPositions, view: LineageView): Edge<LineageEdgeData>[] {
  const { expanded, path, selection, colouring } = view;
  return [...model.flows.values()].flatMap((flow) =>
    linesOf(model, flow, expanded).map((line) => {
      const lit = path === null ? null : line.pairs.some((pair) => path.pairs.has(pair.id));
      const chosen = isChosen(selection, flow, line);
      const { width, opacity, className, zIndex, arrow } = lineLook(lit, chosen);
      // Weight and opacity say what is chosen and lit; the colouring says the rest.
      const worn = lineColouring(colouring, flow, line);
      return {
        id: line.id,
        type: "link",
        source: String(line.fromId),
        target: String(line.toId),
        sourceHandle: line.sourceHandle,
        targetHandle: line.targetHandle,
        label: worn.label,
        labelStyle: { fill: "var(--mantine-color-text)", fontSize: 11, ...(chosen ? { fontWeight: 700 } : {}) },
        labelBgStyle: { fill: "var(--mantine-color-body)" },
        style: { stroke: worn.stroke, strokeWidth: width, strokeDasharray: worn.dash, opacity },
        markerEnd: { type: MarkerType.ArrowClosed, color: worn.stroke, width: arrow, height: arrow },
        className: [className, worn.className].filter(Boolean).join(" "),
        zIndex,
        focusable: false,
        data: { line: line.select, overY: overYOf(model, line, positions) },
      };
    }),
  );
}

/** The labelled boundaries of the databases behind the boxes. */
export function lineageFrames(model: LineageModel, positions: GraphPositions, expanded: ReadonlySet<number>): GraphFrame[] {
  return framesAround(
    [...model.tables.values()].map((table) => ({
      rect: {
        ...(positions[String(table.id)] ?? { x: 0, y: 0 }),
        width: LINEAGE_NODE_WIDTH,
        height: shapeOf(model, table, expanded).height,
      },
      boundaries: [{ key: `database:${table.databaseId}`, kind: "database" as const, label: table.databaseName }],
    })),
  );
}

/** A layout that is on the screen: the answer it was made for, where its tables are and which show all their rows. */
export type DrawnLineage = { model: LineageModel; positions: GraphPositions; expanded: ReadonlySet<number> };

/**
 * Whether two layouts put the same tables in the same places: what a newer answer to one question changed (a mark put on a result,
 * say) then moved nothing, and there is nothing new to look at.
 */
export function samePicture(before: DrawnLineage, after: DrawnLineage): boolean {
  const ids = Object.keys(after.positions);
  return (
    ids.length === Object.keys(before.positions).length &&
    ids.every((id) => before.positions[id]?.x === after.positions[id]?.x && before.positions[id]?.y === after.positions[id]?.y)
  );
}

/**
 * What the view has to hold after a press on a side of a table: where the table was and where it is now, and the bounds of the table
 * with every table the new answer added. Null where one of the two pictures does not have it.
 */
export function toggledBoxes(before: DrawnLineage, after: DrawnLineage, tableId: number) {
  const was = before.positions[String(tableId)];
  const now = after.positions[String(tableId)];
  if (!was || !now) return null;
  const boxes = [...after.model.tables.values()]
    .filter((table) => table.id === tableId || !before.model.tables.has(table.id))
    .map((table) => ({
      ...(after.positions[String(table.id)] ?? { x: 0, y: 0 }),
      width: LINEAGE_NODE_WIDTH,
      height: shapeOf(after.model, table, after.expanded).height,
    }));
  return { was, now, group: union(boxes) };
}

/** The room kept around what was added where the view has to widen for it, in pixels of the screen as it was. */
const ADDED_MARGIN = 24;

const inside = (inner: Rect, outer: Rect) =>
  inner.x >= outer.x &&
  inner.y >= outer.y &&
  inner.x + inner.width <= outer.x + outer.width &&
  inner.y + inner.height <= outer.y + outer.height;

/**
 * The view after a table's side was opened or hidden in a picture that was laid out anew: the table stays where it was on the screen,
 * at the same zoom, when the `group` (the table and what was added) is in sight that way; else the view widens from what was in sight
 * just as far as it takes to hold the group too.
 */
export function viewAfterToggle(
  viewport: Viewport,
  size: { width: number; height: number },
  was: { x: number; y: number },
  now: { x: number; y: number },
  group: Rect,
): { viewport: Viewport } | { bounds: Rect } {
  const d = { x: now.x - was.x, y: now.y - was.y };
  // What was in sight, in the coordinates of the new layout.
  const seen = {
    x: -viewport.x / viewport.zoom + d.x,
    y: -viewport.y / viewport.zoom + d.y,
    width: size.width / viewport.zoom,
    height: size.height / viewport.zoom,
  };
  if (inside(group, seen)) {
    return { viewport: { x: viewport.x - d.x * viewport.zoom, y: viewport.y - d.y * viewport.zoom, zoom: viewport.zoom } };
  }
  const margin = ADDED_MARGIN / viewport.zoom;
  const roomy = { x: group.x - margin, y: group.y - margin, width: group.width + 2 * margin, height: group.height + 2 * margin };
  return { bounds: union([seen, roomy]) };
}
