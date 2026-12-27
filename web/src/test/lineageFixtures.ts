import type { Link } from "../api/assets";
import type { Lineage, LineageColumn, LineageLink, LineagePath, LineagePaths, LineagePathStep, LineageTable } from "../api/lineage";
import { ref } from "./assetFixtures";

export function lineageColumn(overrides: Partial<LineageColumn> = {}): LineageColumn {
  return { id: 101, name: "id", dataType: "bigint", derivedFrom: 0, feeds: 0, ...overrides };
}

export function lineageTable(overrides: Partial<LineageTable> = {}): LineageTable {
  return {
    id: 1,
    name: "orders",
    tableType: "TABLE",
    databaseId: 1,
    databaseName: "shop",
    engine: "POSTGRESQL",
    schemaId: 9,
    schemaName: "public",
    derivedFrom: 0,
    feeds: 0,
    columns: [],
    ...overrides,
  };
}

/** A link from the source of the data to what is derived from it; between two tables unless the columns' tables are given. */
export function lineageLink(id: number, fromId: number, toId: number, overrides: Partial<LineageLink> = {}): LineageLink {
  return { id, fromId, toId, fromTableId: fromId, toTableId: toId, transformation: null, provenance: "DATABASE", ...overrides };
}

export function lineage(overrides: Partial<Lineage> = {}): Lineage {
  return {
    focusId: null,
    tables: [],
    flows: [],
    links: [],
    total: overrides.tables?.length ?? 0,
    truncated: false,
    linksTruncated: false,
    owners: [],
    classifications: [],
    classificationsTruncated: false,
    ...overrides,
  };
}

const columnLink = (id: number, fromId: number, fromTableId: number, toId: number, toTableId: number, overrides: Partial<LineageLink> = {}) =>
  lineageLink(id, fromId, toId, { fromTableId, toTableId, ...overrides });

/**
 * A small shop: `orders` and `order_items` feed `order_totals`, which feeds `customer_totals`. Orders 1 has columns 11 (id) and 12
 * (customer_id); items 2 has 21 (order_id) and 22 (quantity); totals 3 has 31 (order_id), 32 (customer_id) and 33 (items_total);
 * customer totals 4 has 41 (customer_id) and 42 (spent).
 */
export function shopLineage(overrides: Partial<Lineage> = {}): Lineage {
  const tables = [
    lineageTable({
      id: 1,
      name: "orders",
      feeds: 1,
      columns: [lineageColumn({ id: 11, name: "id", feeds: 1 }), lineageColumn({ id: 12, name: "customer_id", feeds: 1 })],
    }),
    lineageTable({
      id: 2,
      name: "order_items",
      feeds: 1,
      columns: [lineageColumn({ id: 21, name: "order_id", feeds: 1 }), lineageColumn({ id: 22, name: "quantity", dataType: "integer", feeds: 1 })],
    }),
    lineageTable({
      id: 3,
      name: "order_totals",
      tableType: "VIEW",
      derivedFrom: 2,
      feeds: 1,
      columns: [
        lineageColumn({ id: 31, name: "order_id", derivedFrom: 2, feeds: 0 }),
        lineageColumn({ id: 32, name: "customer_id", derivedFrom: 1, feeds: 1 }),
        lineageColumn({ id: 33, name: "items_total", dataType: "numeric", derivedFrom: 1, feeds: 1 }),
      ],
    }),
    lineageTable({
      id: 4,
      name: "customer_totals",
      tableType: "VIEW",
      derivedFrom: 1,
      columns: [lineageColumn({ id: 41, name: "customer_id", derivedFrom: 1 }), lineageColumn({ id: 42, name: "spent", dataType: "numeric", derivedFrom: 1 })],
    }),
  ];
  return lineage({
    tables,
    flows: [
      { fromId: 1, toId: 3, tableLinks: 1, columnLinks: 2 },
      { fromId: 2, toId: 3, tableLinks: 1, columnLinks: 2 },
      { fromId: 3, toId: 4, tableLinks: 1, columnLinks: 2 },
    ],
    links: [
      lineageLink(1, 1, 3),
      columnLink(2, 11, 1, 31, 3, { transformation: "COPY" }),
      columnLink(3, 12, 1, 32, 3, { transformation: "COPY" }),
      lineageLink(4, 2, 3),
      columnLink(5, 21, 2, 31, 3),
      columnLink(6, 22, 2, 33, 3, { transformation: "AGGREGATED" }),
      lineageLink(7, 3, 4),
      columnLink(8, 32, 3, 41, 4),
      columnLink(9, 33, 3, 42, 4, { transformation: "AGGREGATED" }),
    ],
    ...overrides,
  });
}

/** What `GET /links/{id}` answers: the note, who entered it and when. */
export function lineageLinkDetail(overrides: Partial<Link> = {}): Link {
  return {
    id: 2,
    kind: "DERIVED_FROM",
    source: ref({ id: 31, kind: "COLUMN", name: "order_id", path: "shop.public.order_totals.order_id", tableId: 3 }),
    target: ref({ id: 11, kind: "COLUMN", name: "id", path: "shop.public.orders.id", tableId: 1 }),
    provenance: "DATABASE",
    constraintName: null,
    transformation: "COPY",
    note: null,
    createdAt: 1_700_000_000_000,
    createdByName: null,
    ...overrides,
  };
}

export function lineagePathStep(fromId: number, toId: number, overrides: Partial<LineagePathStep> = {}): LineagePathStep {
  return { fromId, toId, tableLinks: 1, columnLinks: 2, transformations: [], unstated: true, provenances: ["DATABASE"], toCheck: [], ...overrides };
}

export function lineagePath(nodeIds: number[], overrides: Partial<LineagePath> = {}): LineagePath {
  return { nodeIds, ways: 1, waysCut: false, moreUpstream: false, moreDownstream: false, ...overrides };
}

export function lineagePaths(overrides: Partial<LineagePaths> = {}): LineagePaths {
  return {
    level: "TABLE",
    fromId: null,
    toId: null,
    tables: [],
    steps: [],
    paths: [],
    truncated: false,
    classifications: [],
    checksLeftOut: false,
    ...overrides,
  };
}

/** The paths of tables of the small shop of `shopLineage`, nothing chosen: from `order_items` and from `orders` to `customer_totals`. */
export function shopLineagePaths(overrides: Partial<LineagePaths> = {}): LineagePaths {
  return lineagePaths({
    tables: shopLineage().tables.map((table) => ({ ...table, columns: [] })),
    steps: [
      lineagePathStep(1, 3, { transformations: ["COPY"] }),
      lineagePathStep(2, 3, { transformations: ["AGGREGATED"] }),
      lineagePathStep(3, 4, { transformations: ["COPY", "AGGREGATED"] }),
    ],
    paths: [lineagePath([2, 3, 4]), lineagePath([1, 3, 4])],
    ...overrides,
  });
}
