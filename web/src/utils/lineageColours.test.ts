import { describe, expect, test } from "vitest";
import { DEFAULT_THEME, type MantineColorsTuple } from "@mantine/core";
import type { LineageLink } from "../api/lineage";
import { ownerRef } from "../test/assetFixtures";
import { classificationRef } from "../test/databaseFixtures";
import { contrast } from "../test/contrast";
import { lineage, lineageLink, lineageTable, shopLineage } from "../test/lineageFixtures";
import { theme } from "../theme";
import { LINK_STYLE } from "./catalogGraph";
import { toLineageModel, type ColumnPair, type Flow, type LineageModel } from "./lineageGraph";
import {
  classificationMarks,
  classificationOptions,
  colouringOf,
  columnMark,
  lineColouring,
  MARK_STROKE,
  markStroke,
  NEUTRAL_STROKE,
  nodeColouring,
  ownerColours,
  TRANSFORMATION_STYLE,
  transformationOf,
} from "./lineageColours";

type Said = LineageLink["transformation"];

const pair = (...said: Said[]): ColumnPair => ({
  id: "11:31",
  fromId: 11,
  toId: 31,
  fromTableId: 1,
  toTableId: 3,
  links: said.map((transformation, index) => lineageLink(index + 1, 11, 31, { transformation })),
});
const flow = (pairs: ColumnPair[], tableSaid: Said[] = []): Flow => ({
  id: "1:3",
  fromId: 1,
  toId: 3,
  tableLinks: tableSaid.map((transformation, index) => lineageLink(100 + index, 1, 3, { transformation })),
  pairs,
  columnLinks: pairs.length,
  complete: true,
});
const lineOf = (of: Flow, pairs = of.pairs, label?: string) => ({ pairs, label });

/** `light-dark(a, b)`, `var(--mantine-color-name-shade)` or `color-mix(in srgb, x, black 30%)` as the hex of one scheme. */
function resolve(css: string, scheme: "light" | "dark"): string {
  const both = /^light-dark\((.*)\)$/s.exec(css);
  if (both) {
    // The comma between the two halves is the one outside every bracket.
    let depth = 0;
    const inner = both[1]!;
    for (let at = 0; at < inner.length; at += 1) {
      if (inner[at] === "(") depth += 1;
      else if (inner[at] === ")") depth -= 1;
      else if (inner[at] === "," && depth === 0) {
        return resolve((scheme === "light" ? inner.slice(0, at) : inner.slice(at + 1)).trim(), scheme);
      }
    }
  }
  const mixed = /^color-mix\(in srgb, (.*), black (\d+)%\)$/s.exec(css);
  if (mixed) {
    const kept = 1 - Number(mixed[2]) / 100;
    const hex = resolve(mixed[1]!, scheme);
    return `#${[1, 3, 5].map((i) => Math.round(parseInt(hex.slice(i, i + 2), 16) * kept).toString(16).padStart(2, "0")).join("")}`;
  }
  const shade = /^var\(--mantine-color-([a-z]+)-(\d)\)$/.exec(css);
  if (!shade) throw new Error(`not a colour the test can read: ${css}`);
  const tuple = (theme.colors?.[shade[1]!] ?? DEFAULT_THEME.colors[shade[1]!]) as MantineColorsTuple;
  return tuple[Number(shade[2])] as string;
}

// White and the shell canvas in the light scheme; the body, the canvas greys and React Flow's own ground in the dark one.
const SURFACES = [
  ["light", "#ffffff"],
  ["light", "#f5f6f8"],
  ["dark", DEFAULT_THEME.colors.dark[7]!],
  ["dark", DEFAULT_THEME.colors.dark[8]!],
  ["dark", "#141414"],
] as const;

function expectSeen(stroke: string) {
  for (const [scheme, surface] of SURFACES) {
    expect(contrast(resolve(stroke, scheme), surface), `${stroke} on ${surface}`).toBeGreaterThanOrEqual(3);
  }
}

describe("what happens to the data", () => {
  test.each<[Said, string]>([
    ["COPY", "COPY"],
    ["TRANSFORMED", "TRANSFORMED"],
    ["AGGREGATED", "AGGREGATED"],
    [null, "NONE"],
  ])("one link saying %s is %s", (said, kind) => {
    const of = flow([pair(said)]);
    expect(transformationOf(of, lineOf(of))).toBe(kind);
    expect(lineColouring(colouringOf(null, "transformation"), of, lineOf(of, of.pairs, "×2"))).toEqual({
      ...TRANSFORMATION_STYLE[kind as keyof typeof TRANSFORMATION_STYLE],
      label: "×2",
    });
  });

  test("two links that agree are that, two that differ are mixed", () => {
    const agree = flow([pair("COPY", "COPY")]);
    expect(transformationOf(agree, lineOf(agree))).toBe("COPY");
    const differ = flow([pair("COPY", null)]);
    expect(transformationOf(differ, lineOf(differ))).toBe("MIXED");
  });

  test("the links between columns speak for a line, and those between the tables only where it has no other", () => {
    const columns = flow([pair("AGGREGATED")], ["COPY"]);
    expect(transformationOf(columns, lineOf(columns))).toBe("AGGREGATED");
    const tables = flow([], ["TRANSFORMED"]);
    expect(transformationOf(tables, lineOf(tables))).toBe("TRANSFORMED");
    const silent = flow([]);
    expect(transformationOf(silent, lineOf(silent))).toBe("NONE");
  });

  test("a line that stands for several columns says what all of them say", () => {
    const merged = flow([pair("COPY"), pair("COPY")]);
    expect(transformationOf(merged, lineOf(merged))).toBe("COPY");
    const unlike = flow([pair("COPY"), pair("AGGREGATED")]);
    expect(transformationOf(unlike, lineOf(unlike))).toBe("MIXED");
  });

  test("every kind has a dash of its own", () => {
    const dashes = Object.values(TRANSFORMATION_STYLE).map((style) => style.dash);
    expect(new Set(dashes).size).toBe(dashes.length);
  });

  test.each(Object.entries(TRANSFORMATION_STYLE))("the line of %s is seen on every surface in both schemes", (_, style) => {
    expectSeen(style.stroke);
  });
});

/** `count` tables, ids from `from`. */
const ids = (from: number, count: number) => Array.from({ length: count }, (_, index) => from + index);

/** Nine owners with 1 to 9 tables, the ids of the owners with their counts, and two tables without one. */
function owned() {
  const owners: { id: number; name: string; tableIds: number[] }[] = [];
  let next = 1;
  for (let count = 9; count >= 1; count -= 1) {
    owners.push({ id: count, name: `Team ${count}`, tableIds: ids(next, count) });
    next += count;
  }
  const tables = ids(1, next + 1).map((id) => lineageTable({ id, name: `t${id}` }));
  return lineage({
    tables,
    // In the order of the answer, by name, which is not the order by size.
    owners: [...owners].reverse().map(({ id, name, tableIds }) => ({ owner: ownerRef({ id, key: `team-${id}`, name }), tableIds })),
  });
}

describe("owners", () => {
  test("the seven with the most tables have a colour, the eighth and ninth are others, and a table may have none", () => {
    const colours = ownerColours(toLineageModel(owned()));
    expect(colours.leading.map((entry) => [entry.owner.name, entry.tables])).toEqual(
      [9, 8, 7, 6, 5, 4, 3].map((count) => [`Team ${count}`, count]),
    );
    expect(new Set(colours.leading.map((entry) => entry.stroke)).size).toBe(7);
    expect(colours.otherTables).toBe(3);
    expect(colours.unownedTables).toBe(2);
    expect(colours.byTable.get(43)?.owner.name).toBe("Team 2");
    expect(colours.byTable.get(43)?.stroke).toBe(NEUTRAL_STROKE);
    expect(colours.byTable.has(46)).toBe(false);
  });

  test("ties are broken by name", () => {
    const answer = lineage({
      tables: [lineageTable({ id: 1 }), lineageTable({ id: 2, name: "b" })],
      owners: [
        { owner: ownerRef({ id: 2, key: "zebra", name: "Zebra" }), tableIds: [1] },
        { owner: ownerRef({ id: 3, key: "ant", name: "Ant" }), tableIds: [2] },
      ],
    });
    expect(ownerColours(toLineageModel(answer)).leading.map((entry) => entry.owner.name)).toEqual(["Ant", "Zebra"]);
  });

  test("a line has the colour of the owner of the table it leaves, with the screen's own dash", () => {
    const model = toLineageModel(shopLineage({ owners: [{ owner: ownerRef(), tableIds: [1] }] }));
    const colouring = colouringOf(model, "owner");
    const from = (id: string) => lineColouring(colouring, model.flows.get(id)!, lineOf(model.flows.get(id)!));
    expect(from("1:3")).toEqual({
      stroke: colouring.owners!.leading[0]!.stroke,
      dash: LINK_STYLE.DERIVED_FROM.dash,
      label: undefined,
      className: "",
    });
    expect(from("2:3").stroke).toBe(NEUTRAL_STROKE);
  });

  test("a box wears its owner, a box without one says so, and no box does outside the colouring by owner", () => {
    const model = toLineageModel(shopLineage({ owners: [{ owner: ownerRef(), tableIds: [1] }] }));
    const colouring = colouringOf(model, "owner");
    expect(nodeColouring(colouring, model.tables.get(1)!).owner).toEqual({
      key: "payments",
      name: "Payments squad",
      stroke: colouring.owners!.leading[0]!.stroke,
    });
    expect(nodeColouring(colouring, model.tables.get(2)!).owner).toEqual({ key: null, name: null, stroke: null });
    expect(nodeColouring(colouringOf(model, "transformation"), model.tables.get(1)!).owner).toBeNull();
  });

  test("the colours of the owners and of the others are seen on every surface in both schemes", () => {
    for (const entry of ownerColours(toLineageModel(owned())).leading) expectSeen(entry.stroke);
    expectSeen(NEUTRAL_STROKE);
  });
});

test("without a colouring a line looks as the screen always drew it", () => {
  const of = flow([pair("COPY")]);
  expect(lineColouring(colouringOf(null, "none"), of, lineOf(of, of.pairs, "×2"))).toEqual({
    ...{ stroke: LINK_STYLE.DERIVED_FROM.stroke, dash: LINK_STYLE.DERIVED_FROM.dash },
    label: "×2",
    className: "",
  });
});

const gdpr = classificationRef();
/** Pairs of columns, source then result, as `toCheck` lists them. */
const pairsOf = (...ends: [number, number][]) => ends.map(([fromId, toId]) => ({ fromId, toId }));
/**
 * The shop with `orders.customer_id` and `order_items.quantity` marked and the result of the first to check, unless the carriers
 * and what the server lists to check are given.
 */
const marked = (
  tableIds: number[] = [],
  columnIds: number[] = [12, 22],
  toCheck = pairsOf([12, 32]),
  overrides: Partial<ReturnType<typeof lineage>> = {},
) => toLineageModel(shopLineage({ classifications: [{ classification: gdpr, tableIds, columnIds, toCheck, exempt: [] }], ...overrides }));

const checkedOf = (model: LineageModel) => classificationMarks(model, "gdpr").checks.map((check) => check.pair.id);
const look = (model: LineageModel, id: string, pairs = model.flows.get(id)!.pairs) =>
  lineColouring(colouringOf(model, "classification", "gdpr"), model.flows.get(id)!, { pairs, label: undefined });
const CARRIES = { stroke: MARK_STROKE, dash: undefined, className: "lineage-carries" };
const CHECK = { stroke: MARK_STROKE, dash: "2 4", className: "lineage-check" };
const GRAY = { stroke: NEUTRAL_STROKE, dash: "8 4", className: "" };

describe("what carries a classification", () => {
  test("a column carries it itself or from its table, and not from the column beside it", () => {
    const own = classificationMarks(marked(), "gdpr");
    expect([11, 12, 22].map(own.carriesColumn)).toEqual([false, true, true]);
    expect(own.carriesTable(1)).toBe(false);
    const whole = classificationMarks(marked([1], [], pairsOf([11, 31], [12, 32])), "gdpr");
    expect([11, 12, 22].map(whole.carriesColumn)).toEqual([true, true, false]);
    expect(whole.carriesTable(1)).toBe(true);
  });

  test("nothing carries a key the answer does not list", () => {
    const marks = classificationMarks(marked([1]), "pci");
    expect(marks.classification).toBeNull();
    expect(marks.carriesTable(1)).toBe(false);
    expect(marks.carriesColumn(12)).toBe(false);
    expect(marks.checks).toEqual([]);
    expect(nodeColouring(colouringOf(marked(), "classification", "pci"), marked().tables.get(1)!).marked).toBeNull();
    expect(columnMark(colouringOf(marked(), "classification", "pci"), 12)).toBeNull();
  });
});

describe("what is to check", () => {
  test("is what the answer lists, and nothing is judged here", () => {
    // Column 31 is made by a copy from column 11, which carries it, and is not listed; 33 is listed although only aggregated.
    expect(checkedOf(marked([], [11, 22], pairsOf([22, 33])))).toEqual(["22:33"]);
    expect(checkedOf(marked([], [11, 22], []))).toEqual([]);
  });

  test("goes by the order of the flows, and a listed pair that is not loaded is not drawn", () => {
    const model = marked([], [11, 21, 32], pairsOf([11, 31], [12, 99], [32, 41], [21, 31]));
    expect(checkedOf(model)).toEqual(["11:31", "21:31", "32:41"]);
  });
});

describe("what is said not to need it", () => {
  test("is kept apart from what is to check, each pair with its decision, in the order of the flows", () => {
    const exempt = [
      { id: 8, fromId: 32, toId: 41 },
      { id: 7, fromId: 11, toId: 31 },
      { id: 9, fromId: 12, toId: 99 },
    ];
    const model = toLineageModel(
      shopLineage({ classifications: [{ classification: gdpr, tableIds: [], columnIds: [11, 32], toCheck: [], exempt }] }),
    );
    const marks = classificationMarks(model, "gdpr");
    expect([...marks.exempt]).toEqual([["32:41", 8], ["11:31", 7], ["12:99", 9]]);
    expect(marks.decided.map((entry) => entry.pair.id)).toEqual(["11:31", "32:41"]);
    expect(marks.checks).toEqual([]);
    expect(columnMark(colouringOf(model, "classification", "gdpr"), 31)).toBeNull();
    expect(look(model, "1:3")).toMatchObject(CARRIES);
  });
});

describe("what a classification draws", () => {
  test("a link between two tables is coloured only when the table it leaves carries it", () => {
    const drawn = { links: [lineageLink(1, 1, 3)], flows: [{ fromId: 1, toId: 3, tableLinks: 1, columnLinks: 0 }] };
    expect(look(marked([], [12], [], drawn), "1:3")).toMatchObject(GRAY);
    expect(look(marked([1], [], [], drawn), "1:3")).toMatchObject(CARRIES);
  });

  test("a pair inside one table that is to check is counted on its box", () => {
    const model = marked([], [11], pairsOf([11, 12]), {
      flows: [{ fromId: 1, toId: 1, tableLinks: 0, columnLinks: 1 }],
      links: [lineageLink(1, 11, 12, { fromTableId: 1, toTableId: 1 })],
    });
    expect(checkedOf(model)).toEqual(["11:12"]);
    expect(nodeColouring(colouringOf(model, "classification", "gdpr"), model.tables.get(1)!).marked).toMatchObject({ carrying: 1, checks: 1 });
  });

  test("a line that stands for several takes a check over what carries, and what carries over gray", () => {
    const model = marked();
    const flow = model.flows.get("1:3")!;
    expect(look(model, "1:3")).toEqual({ ...CHECK, label: "!" });
    expect(look(model, "1:3", [flow.pairs[0]!])).toEqual({ ...GRAY, label: undefined });
    expect(look(model, "2:3")).toEqual({ ...CARRIES, label: undefined });
    expect(look(model, "3:4")).toEqual({ ...GRAY, label: undefined });
    expect(lineColouring(colouringOf(model, "classification", "gdpr"), flow, { pairs: flow.pairs, label: "×2" }).label).toBe("! ×2");
  });

  test("a box says whether it carries it or how many of its columns do, and how many are to check", () => {
    // Also 21 to 31, which carries it through its table.
    const model = marked([2], [12], pairsOf([12, 32], [21, 31]));
    const of = (id: number) => nodeColouring(colouringOf(model, "classification", "gdpr"), model.tables.get(id)!).marked;
    expect(of(1)).toEqual({ name: "GDPR", carries: false, carrying: 1, checks: 0 });
    expect(of(2)).toEqual({ name: "GDPR", carries: true, carrying: 0, checks: 0 });
    expect(of(3)).toEqual({ name: "GDPR", carries: false, carrying: 0, checks: 2 });
    const colouring = colouringOf(model, "classification", "gdpr");
    expect([12, 21, 32, 11].map((id) => columnMark(colouring, id))).toEqual(["carries", "carries", "check", null]);
  });

  test("the choices are those of the answer, each with what is to check", () => {
    const pci = classificationRef({ id: 2, key: "pci", name: "PCI" });
    const model = toLineageModel(
      shopLineage({
        classifications: [
          { classification: gdpr, tableIds: [], columnIds: [12], toCheck: pairsOf([12, 32]), exempt: [] },
          { classification: pci, tableIds: [4], columnIds: [], toCheck: [], exempt: [] },
        ],
      }),
    );
    expect(classificationOptions(model)).toEqual([
      { classification: gdpr, checks: 1 },
      { classification: pci, checks: 0 },
    ]);
  });

  test("two marked columns into one result are two pairs to check and one result", () => {
    const model = marked([], [11, 21], pairsOf([11, 31], [21, 31]));
    const marks = classificationMarks(model, "gdpr");
    expect(marks.checks.map((check) => check.pair.id)).toEqual(["11:31", "21:31"]);
    expect([...marks.checkedColumns]).toEqual([31]);
    expect(classificationOptions(model)).toEqual([{ classification: gdpr, checks: 1 }]);
    expect(nodeColouring(colouringOf(model, "classification", "gdpr"), model.tables.get(3)!).marked).toMatchObject({ checks: 1 });
  });

  test("nothing is drawn without a key, and nothing where the answer carries too many marks", () => {
    expect(colouringOf(marked(), "classification", null).marks).toBeNull();
    const truncated = toLineageModel(shopLineage({ classificationsTruncated: true }));
    expect(colouringOf(truncated, "classification", "gdpr").marks).toBeNull();
    const flow = truncated.flows.get("1:3")!;
    expect(lineColouring(colouringOf(truncated, "classification", "gdpr"), flow, { pairs: flow.pairs, label: undefined }).stroke).toBe(
      LINK_STYLE.DERIVED_FROM.stroke,
    );
  });

  const COLOURS = ["gray", "red", "pink", "grape", "violet", "indigo", "blue", "cyan", "teal", "green", "lime", "yellow", "orange", "dark"] as const;

  test.each(COLOURS)("the stroke of %s is seen on every surface in both schemes", (color) => {
    expectSeen(markStroke(color));
  });
});
