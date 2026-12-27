import { describe, expect, test } from "vitest";
import { link, ref } from "../test/assetFixtures";
import { classificationRef } from "../test/databaseFixtures";
import { lineageColumn, lineagePath, lineagePaths, lineagePathStep, lineageTable, shopLineagePaths } from "../test/lineageFixtures";
import { endName, endOf, endPath, stepNotes, toPathRows, withSomethingToCheck } from "./lineagePaths";

const orders = lineageTable({ id: 1, name: "orders", columns: [lineageColumn({ id: 11, name: "total" })] });
const report = lineageTable({ id: 2, name: "report", databaseId: 2, databaseName: "warehouse", schemaName: null, columns: [lineageColumn({ id: 21, name: "spent" })] });
const back = lineageTable({ id: 3, name: "back", columns: [lineageColumn({ id: 31, name: "amount" })] });

describe("the rows of the list of paths", () => {
  test("name their tables and places, and keep the order of the answer", () => {
    const rows = toPathRows(shopLineagePaths());
    expect(rows.map((row) => row.key)).toEqual(["2>3>4", "1>3>4"]);
    expect(rows[0].nodes.map(endName)).toEqual(["order_items", "order_totals", "customer_totals"]);
    expect(rows[0].nodes.map(endPath)[0]).toBe("shop.public.order_items");
    expect(rows[0].steps.map((step) => [step.from.id, step.to.id])).toEqual([
      [2, 3],
      [3, 4],
    ]);
    expect(rows[0].databases).toEqual(["shop"]);
  });

  test("say what happens on the way once each, in the order met, and whether a link does not say", () => {
    const [first, second] = toPathRows(shopLineagePaths());
    expect(first.transformations).toEqual(["AGGREGATED", "COPY"]);
    expect(second.transformations).toEqual(["COPY", "AGGREGATED"]);
    expect(first.unstated).toBe(true);
    const stated = toPathRows(shopLineagePaths({ steps: shopLineagePaths().steps.map((step) => ({ ...step, unstated: false })) }));
    expect(stated[0].unstated).toBe(false);
  });

  test("at the level of columns name the column, and the databases in the order met", () => {
    const answer = lineagePaths({
      level: "COLUMN",
      tables: [orders, report, back],
      steps: [lineagePathStep(11, 21), lineagePathStep(21, 31)],
      paths: [lineagePath([11, 21, 31])],
    });
    const [row] = toPathRows(answer);
    expect(row.nodes.map(endName)).toEqual(["orders.total", "report.spent", "back.amount"]);
    // An engine without schemas has one level less.
    expect(row.nodes.map(endPath)).toEqual(["shop.public.orders.total", "warehouse.report.spent", "shop.public.back.amount"]);
    expect(row.databases).toEqual(["shop", "warehouse", "shop"]);
    expect(endOf(answer, 1)).toEqual({ id: 1, table: orders, column: null });
    expect(endOf(answer, 21)?.column?.name).toBe("spent");
    expect(endOf(answer, 99)).toBeUndefined();
  });

  test("name a database again where the path comes back to it", () => {
    const stay = lineageTable({ id: 4, name: "stay", databaseId: 2, databaseName: "warehouse" });
    const [row] = toPathRows(
      lineagePaths({
        tables: [orders, report, stay, back],
        steps: [lineagePathStep(1, 2), lineagePathStep(2, 4), lineagePathStep(4, 3)],
        paths: [lineagePath([1, 2, 4, 3])],
      }),
    );
    expect(row.databases).toEqual(["shop", "warehouse", "shop"]);
  });

  test("name what a path goes through by its name, and by its whole path where another node of the answer has the name too", () => {
    const twin = lineageTable({ id: 5, name: "report", columns: [lineageColumn({ id: 51, name: "spent" })] });
    const [first, second] = toPathRows(
      lineagePaths({
        tables: [orders, report, back, twin],
        steps: [lineagePathStep(1, 2), lineagePathStep(2, 3), lineagePathStep(1, 5), lineagePathStep(5, 3)],
        paths: [lineagePath([1, 2, 3]), lineagePath([1, 5, 3])],
      }),
    );
    expect(first.through).toEqual(["warehouse.report"]);
    expect(second.through).toEqual(["shop.public.report"]);
    expect(toPathRows(shopLineagePaths())[0].through).toEqual(["order_totals"]);
    const [columns] = toPathRows(
      lineagePaths({
        level: "COLUMN",
        tables: [orders, report, back, twin],
        steps: [lineagePathStep(11, 21), lineagePathStep(21, 51), lineagePathStep(51, 31)],
        paths: [lineagePath([11, 21, 51, 31])],
      }),
    );
    expect(columns.through).toEqual(["warehouse.report.spent", "shop.public.report.spent"]);
  });

  test("are to check for what any of their steps is, each once and in the order of the answer", () => {
    const gdpr = classificationRef({ id: 7 });
    const pci = classificationRef({ id: 2, key: "pci", name: "PCI" });
    const other = classificationRef({ id: 3, key: "other", name: "Other" });
    const [first, second] = toPathRows(
      shopLineagePaths({
        // The order of the registry, which is not that of the ids, and not that in which the steps meet them.
        classifications: [gdpr, pci, other],
        steps: [
          lineagePathStep(1, 3),
          lineagePathStep(2, 3, { toCheck: [2] }),
          lineagePathStep(3, 4, { toCheck: [7, 2] }),
        ],
      }),
    );
    expect(first.toCheck).toEqual([gdpr, pci]);
    expect(first.steps.map((step) => step.toCheck)).toEqual([[pci], [gdpr, pci]]);
    expect(second.toCheck).toEqual([gdpr, pci]);
    expect(second.steps.map((step) => step.toCheck)).toEqual([[], [gdpr, pci]]);
    expect(toPathRows(shopLineagePaths())[0].toCheck).toEqual([]);
  });

  test("can be narrowed to those with something to check, in the order they were in", () => {
    const shop = shopLineagePaths();
    const rows = toPathRows({
      ...shop,
      classifications: [classificationRef()],
      steps: shop.steps.map((step) => (step.fromId === 2 ? { ...step, toCheck: [1] } : step)),
    });
    expect(withSomethingToCheck(rows).map((row) => row.key)).toEqual(["2>3>4"]);
    expect(withSomethingToCheck(toPathRows(shop))).toEqual([]);
  });

  test("leave out a path of which a node or a step is not in the answer", () => {
    const whole = shopLineagePaths();
    expect(toPathRows({ ...whole, steps: whole.steps.slice(1) }).map((row) => row.key)).toEqual(["2>3>4"]);
    expect(toPathRows({ ...whole, tables: whole.tables.filter((table) => table.id !== 2) }).map((row) => row.key)).toEqual(["1>3>4"]);
  });
});

describe("the notes of a step", () => {
  // Data flows from orders.total (11 of table 1) to report.spent (21 of table 2); the link is stored from the result.
  const spent = ref({ id: 21, name: "spent", tableId: 2 });
  const total = ref({ id: 11, name: "total", tableId: 1 });
  const derived = (id: number, overrides: Parameters<typeof link>[0] = {}) =>
    link({ id, kind: "DERIVED_FROM", source: spent, target: total, note: "why", ...overrides });
  const columns = { from: { id: 11 }, to: { id: 21 } };
  const tables = { from: { id: 1 }, to: { id: 2 } };
  const ids = (links: ReturnType<typeof link>[], step: typeof columns, atTables: boolean) =>
    stepNotes(links, step, atTables).map((entry) => entry.id);

  test("are read against the direction the link is stored in", () => {
    const backwards = derived(2, { source: total, target: spent });
    expect(ids([derived(1), backwards], columns, false)).toEqual([1]);
    expect(ids([derived(1), backwards], tables, true)).toEqual([1]);
  });

  test("at the level of tables are those of any columns of the two, and of the tables themselves", () => {
    const whole = derived(2, {
      source: ref({ id: 2, kind: "TABLE", name: "report", tableId: null }),
      target: ref({ id: 1, kind: "TABLE", name: "orders", tableId: null }),
    });
    const other = derived(3, { source: ref({ id: 22, name: "other", tableId: 2 }), target: ref({ id: 12, name: "more", tableId: 1 }) });
    expect(ids([derived(1), whole, other], tables, true)).toEqual([1, 2, 3]);
    expect(ids([derived(1), whole, other], columns, false)).toEqual([1]);
  });

  test("leave out another kind, an end that is gone, a blank note and another pair", () => {
    const left = [
      derived(1, { kind: "REFERENCES" }),
      derived(2, { source: { ...spent, state: "REMOVED" } }),
      derived(3, { target: { ...total, state: "REMOVED" } }),
      derived(4, { note: null }),
      derived(5, { note: "  \n " }),
      derived(6, { target: ref({ id: 31, name: "amount", tableId: 3 }) }),
      derived(7, { source: ref({ id: 41, name: "sum", tableId: 4 }) }),
    ];
    expect(ids(left, columns, false)).toEqual([]);
    expect(ids(left, tables, true)).toEqual([]);
    expect(ids([...left, derived(8)], tables, true)).toEqual([8]);
  });
});
