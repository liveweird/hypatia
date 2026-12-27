// What colours the Lineage picture: the colouring a person chose, and what a line and a box wear in it. Pure, and without words
// (.claude/docs/web/lineage.md "Colouring"). Nothing here changes a size: the layout never sees a colouring, so choosing one moves no box.

import type { LineageLink, LineageTable } from "../api/lineage";
import type { components } from "../api/schema";
import { LINK_STYLE } from "./catalogGraph";
import { CATEGORY_PALETTE, LINE_DASHES, lineStyle } from "./chartColors";
import type { ColourBy } from "./colourings";
import type { ColumnPair, Flow, LineageModel } from "./lineageGraph";
import { darkened } from "./readableColor";

type OwnerRef = components["schemas"]["OwnerRef"];
type ClassificationRef = components["schemas"]["ClassificationRef"];

/** A shade as chart colours name it (`blue.7`), as CSS. */
const cssShade = (color: string) => `var(--mantine-color-${color.replace(".", "-")})`;

/** What says nothing: no owner of a colour of its own, no transformation stated. */
export const NEUTRAL_STROKE = LINK_STYLE.REFERENCES.stroke;

export type Transformation = NonNullable<LineageLink["transformation"]> | "NONE" | "MIXED";
export type LineLook = { stroke: string; dash: string | undefined };

const series = (index: number): LineLook => {
  const { color, strokeDasharray } = lineStyle(index);
  return { stroke: cssShade(color), dash: strokeDasharray };
};

/** Told apart by the dash as much as by the colour. */
export const TRANSFORMATION_STYLE: Record<Transformation, LineLook & { className: string }> = {
  COPY: { ...series(0), className: "lineage-t-copy" },
  TRANSFORMED: { ...series(1), className: "lineage-t-transformed" },
  AGGREGATED: { ...series(2), className: "lineage-t-aggregated" },
  NONE: { stroke: NEUTRAL_STROKE, dash: LINE_DASHES[3], className: "lineage-t-none" },
  MIXED: { stroke: NEUTRAL_STROKE, dash: LINE_DASHES[5], className: "lineage-t-mixed" },
};

/** What the links behind one drawn line say: those between columns, and those between the tables only where it has no other. */
export function transformationOf(flow: Flow, line: { pairs: ColumnPair[] }): Transformation {
  const links = line.pairs.length > 0 ? line.pairs.flatMap((pair) => pair.links) : flow.tableLinks;
  const said = new Set<Transformation>(links.map((link) => link.transformation ?? "NONE"));
  if (said.size > 1) return "MIXED";
  return [...said][0] ?? "NONE";
}

export type OwnerColours = {
  /** The owner in effect of each table that has one, with its colour of this picture. */
  byTable: ReadonlyMap<number, { owner: OwnerRef; stroke: string }>;
  /** The owners with a colour of their own, the one with the most tables first. */
  leading: { owner: OwnerRef; stroke: string; tables: number }[];
  /** How many tables have an owner without a colour of its own, and how many have none. */
  otherTables: number;
  unownedTables: number;
};

/** The colours of the owners in this picture: the palette's, in its order, for those with the most tables; ties by name. */
export function ownerColours(model: LineageModel): OwnerColours {
  const ranked = model.lineage.owners
    .map(({ owner, tableIds }) => ({ owner, tableIds: tableIds.filter((id) => model.tables.has(id)) }))
    .filter((entry) => entry.tableIds.length > 0)
    .sort((a, b) => b.tableIds.length - a.tableIds.length || a.owner.name.localeCompare(b.owner.name) || a.owner.id - b.owner.id);
  const byTable = new Map<number, { owner: OwnerRef; stroke: string }>();
  const leading: OwnerColours["leading"] = [];
  let owned = 0;
  let otherTables = 0;
  ranked.forEach(({ owner, tableIds }, index) => {
    // Never cycled: past the palette an owner is one of the others.
    const color = CATEGORY_PALETTE[index];
    const stroke = color === undefined ? NEUTRAL_STROKE : cssShade(color);
    if (color === undefined) otherTables += tableIds.length;
    else leading.push({ owner, stroke, tables: tableIds.length });
    owned += tableIds.length;
    for (const id of tableIds) byTable.set(id, { owner, stroke });
  });
  return { byTable, leading, otherTables, unownedTables: model.tables.size - owned };
}

/**
 * The stroke of a classification's lines and icons, in its registry colour: a chromatic one darkened in the light scheme as the
 * text of its badges is (shade 9 of yellow is just under 3:1 on white) and its shade 4 in the dark one.
 */
export function markStroke(color: ClassificationRef["color"]): string {
  if (color === "gray") return NEUTRAL_STROKE;
  if (color === "dark") return "light-dark(var(--mantine-color-dark-9), var(--mantine-color-dark-1))";
  return `light-dark(${darkened(color)}, var(--mantine-color-${color}-4))`;
}

/** The variable the canvas sets to the stroke of the one classification it draws; a plain name is safe in an arrow's id. */
export const MARK_VARIABLE = "--lineage-mark";
export const MARK_STROKE = `var(${MARK_VARIABLE})`;

/** One result to check, as the answer lists it: a pair of columns, with the flow it is part of. */
type Check = { flow: Flow; pair: ColumnPair };

export type ClassificationMarks = {
  /** Null where nothing in the answer carries the key asked for: nothing is then marked or to check. */
  classification: ClassificationRef | null;
  /** On the table itself, its schema or its database; not merely on some of its columns. */
  carriesTable: (tableId: number) => boolean;
  /** On the column itself or on its table, in the sense above. */
  carriesColumn: (columnId: number) => boolean;
  /** In the order of the flows: one for each pair, so a result made from two marked columns is here twice. */
  checks: Check[];
  checkedPairs: ReadonlySet<string>;
  checkedColumns: ReadonlySet<number>;
  /** The pairs whose result a person has said does not need it: the decision of each, by the pair's id. */
  exempt: ReadonlyMap<string, number>;
  /** Those pairs, in the order of the flows. */
  decided: Check[];
};

/**
 * What one classification draws. Nothing is judged here: what is to check, and what has been decided about, is what the answer lists
 * under it (`toCheck` and `exempt`, decided by the server: `.claude/docs/catalog-model.md` "Results to check"). What carries it is worked out for the drawing alone.
 */
export function classificationMarks(model: LineageModel, key: string): ClassificationMarks {
  const found = model.lineage.classifications.find((entry) => entry.classification.key === key);
  const tables = new Set(found?.tableIds);
  const columns = new Set(found?.columnIds);
  const carriesTable = (tableId: number) => tables.has(tableId);
  const carriesColumn = (columnId: number) => {
    const tableId = model.columns.get(columnId)?.tableId;
    return columns.has(columnId) || (tableId !== undefined && tables.has(tableId));
  };
  // Named as a `ColumnPair.id` is. In the order of the flows, not of the answer: the list reads as the picture is drawn.
  const pairId = ({ fromId, toId }: { fromId: number; toId: number }) => `${fromId}:${toId}`;
  const listed = new Set(found?.toCheck.map(pairId));
  const exempt = new Map(found?.exempt.map((pair) => [pairId(pair), pair.id]));
  const inFlowOrder = (wanted: { has: (id: string) => boolean }): Check[] =>
    [...model.flows.values()].flatMap((flow) => flow.pairs.filter((pair) => wanted.has(pair.id)).map((pair) => ({ flow, pair })));
  const checks = inFlowOrder(listed);
  return {
    classification: found?.classification ?? null,
    carriesTable,
    carriesColumn,
    checks,
    checkedPairs: new Set(checks.map((check) => check.pair.id)),
    checkedColumns: new Set(checks.map((check) => check.pair.toId)),
    exempt,
    decided: inFlowOrder(exempt),
  };
}

/**
 * Every classification of the answer, in the order of the registry, with the number of its results to check: columns, as a box
 * counts them, not the pairs that lead to them.
 */
export function classificationOptions(model: LineageModel): { classification: ClassificationRef; checks: number }[] {
  return model.lineage.classifications.map(({ classification }) => ({
    classification,
    checks: classificationMarks(model, classification.key).checkedColumns.size,
  }));
}

/** The colouring in force over one answer. */
export type Colouring = {
  by: ColourBy;
  /** The classification asked for, by key; only the colouring by classification has one. */
  key: string | null;
  owners: OwnerColours | null;
  /** Null without a classification, and where the answer lists none because it carries too many: nothing is then drawn of it. */
  marks: ClassificationMarks | null;
};

export function colouringOf(model: LineageModel | null, by: ColourBy, key: string | null = null): Colouring {
  const marked = model !== null && by === "classification" && key !== null && !model.lineage.classificationsTruncated;
  return {
    by,
    key: by === "classification" ? key : null,
    owners: model && by === "owner" ? ownerColours(model) : null,
    marks: marked ? classificationMarks(model, key) : null,
  };
}

export type LineColouring = LineLook & { label: string | undefined; className: string };

/** A line that stands for several links takes the first of these that holds for any of them. */
function markedLine(
  marks: ClassificationMarks,
  flow: Flow,
  line: { pairs: ColumnPair[]; label: string | undefined },
): LineColouring {
  if (line.pairs.some((pair) => marks.checkedPairs.has(pair.id))) {
    const label = line.label ? `! ${line.label}` : "!";
    return { stroke: MARK_STROKE, dash: "2 4", label, className: "lineage-check" };
  }
  if (marks.carriesTable(flow.fromId) || line.pairs.some((pair) => marks.carriesColumn(pair.fromId))) {
    return { stroke: MARK_STROKE, dash: undefined, label: line.label, className: "lineage-carries" };
  }
  return { stroke: NEUTRAL_STROKE, dash: LINK_STYLE.DERIVED_FROM.dash, label: line.label, className: "" };
}

/** What one drawn line wears. */
export function lineColouring(
  colouring: Colouring,
  flow: Flow,
  line: { pairs: ColumnPair[]; label: string | undefined },
): LineColouring {
  const { dash } = LINK_STYLE.DERIVED_FROM;
  const plain = { stroke: LINK_STYLE.DERIVED_FROM.stroke, dash, label: line.label, className: "" };
  if (colouring.by === "transformation") return { ...TRANSFORMATION_STYLE[transformationOf(flow, line)], label: line.label };
  if (colouring.marks) return markedLine(colouring.marks, flow, line);
  // The colour of the table the data leaves, so a line of one team's colour into another's box is where data changes hands.
  if (colouring.owners) return { ...plain, stroke: colouring.owners.byTable.get(flow.fromId)?.stroke ?? NEUTRAL_STROKE };
  return plain;
}

export type NodeColouring = {
  /** Null outside the colouring by owner; all of its members null for a table without one. */
  owner: { key: string | null; name: string | null; stroke: string | null } | null;
  /** Null outside the colouring by a classification that something shown carries. */
  marked: {
    name: string;
    /** The table has it itself or from above; else how many of its columns in the picture do. */
    carries: boolean;
    carrying: number;
    /** How many of its columns are results to check. */
    checks: number;
  } | null;
};

function markedNode(marks: ClassificationMarks | null, table: LineageTable): NodeColouring["marked"] {
  if (!marks?.classification) return null;
  const carries = marks.carriesTable(table.id);
  return {
    name: marks.classification.name,
    carries,
    carrying: carries ? 0 : table.columns.filter((column) => marks.carriesColumn(column.id)).length,
    checks: table.columns.filter((column) => marks.checkedColumns.has(column.id)).length,
  };
}

/** What one box wears. */
export function nodeColouring(colouring: Colouring, table: LineageTable): NodeColouring {
  const marked = markedNode(colouring.marks, table);
  if (!colouring.owners) return { owner: null, marked };
  const found = colouring.owners.byTable.get(table.id);
  return { owner: { key: found?.owner.key ?? null, name: found?.owner.name ?? null, stroke: found?.stroke ?? null }, marked };
}

/** What the row of a column wears. */
export function columnMark(colouring: Colouring, columnId: number): "carries" | "check" | null {
  const { marks } = colouring;
  if (!marks?.classification) return null;
  if (marks.checkedColumns.has(columnId)) return "check";
  return marks.carriesColumn(columnId) ? "carries" : null;
}
