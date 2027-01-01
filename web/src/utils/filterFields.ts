// The filters of every list page, each ONE field: its address parameter, where it is remembered, what it may be and what it asks the
// API. To give a view a filter, add its field here and its control to the page; the address, the remembered value, the count of
// active filters, "Clear all" and the request follow from the field. The parameter names are a public, stable contract
// (.claude/docs/web/filters-in-the-address.md).

import { DATA_ORIGINS, LINK_KINDS, TABLE_TYPES, type DataOrigin, type LinkKind, type TableType } from "../api/assets";
import { GRAPH_DEPTHS, GRAPH_LEVELS } from "../api/graph";
import { LINEAGE_CHECK_STATES } from "../api/lineageChecks";
import { OWNER_QUESTION_STATES } from "../api/ownerQuestions";
import { MAX_QUERY_LENGTH } from "../api/queries";
import { LINEAGE_MAX_DEPTH, LINEAGE_MAX_OPENED } from "./limits";
import { COLOURINGS } from "./colourings";
import { TOADIE_LINK_FILTERS, type ToadieLinkFilter } from "../api/toadie";
import {
  SUGGESTED_LINK_ACTIONS,
  SUGGESTION_CONDITIONS,
  SUGGESTION_KINDS,
  SUGGESTION_STATUSES,
  type SuggestedLinkAction,
  type SuggestionCondition,
  type SuggestionKind,
} from "../api/suggestions";
import {
  buildSearch,
  choiceField,
  defineField,
  flagField,
  idField,
  idListField,
  INVALID,
  isKey,
  isRemembered,
  keyField,
  listField,
  numberChoiceField,
  pinField,
  requiredChoiceField,
  sortField,
  textField,
  triStateField,
  viewChoiceField,
  viewFlagField,
  type Field,
  type FieldSet,
  type Pin,
  type Values,
} from "./viewAddress";

export type { Pin };

/** The owner filter's choice that stands for "without an owner": an owner's key never has an underscore. */
export const NO_OWNER = "_none";

const isLinkKind = (value: unknown): value is LinkKind => (LINK_KINDS as readonly string[]).includes(value as string);

/** "Only assets of no classification": `unclassified=true`. Remembered as it always was, `"unclassified"` or none. */
const coverage = defineField<"unclassified" | null>({
  params: ["unclassified"],
  stored: "filter.coverage",
  initial: null,
  valid: (v) => v === null || v === "unclassified",
  decode: (address) => {
    const all = address.getAll("unclassified");
    if (all.length === 0) return undefined;
    if (all.length !== 1 || (all[0] !== "true" && all[0] !== "false")) return INVALID;
    return all[0] === "true" ? "unclassified" : null;
  },
  encode: (value) => (value === "unclassified" ? [["unclassified", "true"]] : []),
  api: (value) => ({ unclassified: value === "unclassified" ? true : undefined }),
  group: "asset",
});

/** An owner's key, NO_OWNER (`unowned=true`) or none. A key whose owner is gone stays until it is cleared: the panel shows it. */
const owner = defineField<string | null>({
  params: ["owner", "unowned"],
  stored: "filter.owner",
  initial: null,
  valid: (v) => v === null || isKey(v),
  decode: (address) => {
    const keys = address.getAll("owner");
    const unowned = address.getAll("unowned");
    if (keys.length === 0 && unowned.length === 0) return undefined;
    if (unowned.length > 0) return unowned.length === 1 && unowned[0] === "true" && keys.length === 0 ? NO_OWNER : INVALID;
    return keys.length === 1 ? keys[0] : INVALID;
  },
  encode: (value) => (value === null ? [] : value === NO_OWNER ? [["unowned", "true"]] : [["owner", value]]),
  api: (value) => (value === null ? {} : value === NO_OWNER ? { unowned: true } : { owner: [value] }),
  group: "asset",
});

const q = textField("q", "filter.q", { group: "asset" });
const databaseId = idField("databaseId", "filter.databaseId", { group: "asset" });
const schemaId = idField("schemaId", "filter.schemaId", { group: "asset" });

/** The filters the asset lists, the explorer and the graph share. */
const ASSET_FILTERS = {
  q,
  databaseId,
  schemaId,
  classification: {
    ...listField("classification", "filter.classification", isKey, { group: "asset" }),
    api: (value: string[], all: Record<string, unknown>) => ({
      classification: all.coverage === null && value.length > 0 ? value : undefined,
    }),
    // "Not classified" says no classification at all, so the keys are not in force, and the Filters button counts one filter.
    inForce: (_: string[], all: Record<string, unknown>) => all.coverage === null,
  },
  coverage,
  owner,
  origin: choiceField<DataOrigin>("origin", "filter.origin", DATA_ORIGINS, { group: "asset" }),
  described: triStateField("described", "filter.described", { group: "asset" }),
  // Tables and the graph only: the columns' list sets it back to none, so an address cannot put an invisible filter on it.
  tableType: choiceField<TableType>("tableType", "filter.tableType", TABLE_TYPES, { group: "asset" }),
  // By the references to Toadie in effect; one on a database or a schema counts for what is below it (the server judges that).
  toadieReference: choiceField<ToadieLinkFilter>("toadieReference", "filter.toadieReference", TOADIE_LINK_FILTERS, { group: "asset" }),
};
export type AssetFilterFields = typeof ASSET_FILTERS;

/** Tables and columns are listed as they are in their database unless asked for the removed ones: `state=REMOVED`. */
const state = defineField<"ACTIVE" | "REMOVED" | null>({
  params: ["state"],
  stored: "filter.state",
  initial: null,
  valid: (v) => v === null || v === "ACTIVE" || v === "REMOVED",
  decode: (address) => {
    const all = address.getAll("state");
    if (all.length === 0) return undefined;
    if (all.length !== 1 || (all[0] !== "ACTIVE" && all[0] !== "REMOVED")) return INVALID;
    return all[0] === "REMOVED" ? "REMOVED" : null;
  },
  encode: (value) => (value === "REMOVED" ? [["state", "REMOVED"]] : []),
  api: (value) => ({ state: value === "REMOVED" ? "REMOVED" : undefined }),
});
// What the two lists ask about what waits, which the graph does not: it is not among the shared filters, so a remembered value can
// never reach the graph's request (`Graph.test.tsx` pins it).
const WAITING = { waitingSuggestions: triStateField("hasWaitingSuggestions", "filter.waitingSuggestions") };

const TABLE_SORT_FIELDS: readonly string[] = ["name", "path", "rowEstimate"];
const ALL_SORT_FIELDS = ["name", "path", "rowEstimate", "dataType", "byteLength"] as const;

/** Tables and columns are one set: what only one of them has is set back to its default for the other, with the note an address gets. */
export const LIST_FIELDS = {
  ...ASSET_FILTERS,
  state,
  ...WAITING,
  dataType: textField("dataType", "filter.dataType"),
  linked: choiceField<LinkKind>("linked", "filter.linked", LINK_KINDS),
  sort: sortField(ALL_SORT_FIELDS, "path"),
};
type ListValues = Values<typeof LIST_FIELDS>;

function normalizeTables(values: ListValues): ListValues {
  let next = withoutOrphanSchema(values);
  if (next.dataType !== "" || next.linked !== null) next = { ...next, dataType: "", linked: null };
  if (!TABLE_SORT_FIELDS.includes(next.sort.field)) next = { ...next, sort: LIST_FIELDS.sort.initial };
  return next;
}
function normalizeColumns(values: ListValues): ListValues {
  let next = withoutOrphanSchema(values);
  if (next.tableType !== null) next = { ...next, tableType: null };
  if (next.sort.field === "rowEstimate") next = { ...next, sort: LIST_FIELDS.sort.initial };
  return next;
}
export const normalizeList = (kind: "TABLE" | "COLUMN") => (kind === "TABLE" ? normalizeTables : normalizeColumns);

export const GRAPH_FIELDS = {
  ...ASSET_FILTERS,
  // Both are filters for the address and the memory, but their controls stand above the graph, not in the Filters drawer.
  linkKinds: { ...listField("linkKind", "linkKinds", isLinkKind), outsideDrawer: true },
  linkedOnly: { ...flagField("linkedOnly", "linkedOnly"), outsideDrawer: true },
  // The rest is the view's own: it is not a filter, and a link that has only these still opens with the person's filters.
  level: viewChoiceField("level", "level", GRAPH_LEVELS, "TABLE"),
  depth: numberChoiceField("depth", "depth", GRAPH_DEPTHS, 1),
  focusId: idField("focusId", null, { filter: false }),
  query: textField("query", null, { max: MAX_QUERY_LENGTH, typed: false, filter: false }),
  // The switch "Show suggested links": off at first, remembered, and in the address, but never a filter and never a parameter of the
  // graph's request: what it asks for is a read of its own (`POST /graph/suggested-links`).
  suggestedLinks: viewFlagField("suggestedLinks", "suggestedLinks"),
};
/** How many steps a focused lineage can be asked for on each side. */
const LINEAGE_DEPTHS: ReadonlyArray<number> = Array.from({ length: LINEAGE_MAX_DEPTH + 1 }, (_, steps) => steps);

/**
 * The Lineage page. The database is its one filter; the focus, the steps, the tables opened one by one, the picked column and the
 * colouring of the picture, which of the two views is shown, and the level and the two ends of the list of paths are the view's own
 * state.
 */
export const LINEAGE_FIELDS = {
  databaseId: idField("databaseId", "filter.databaseId"),
  focusId: idField("focusId", null, { filter: false }),
  // The browser's own: the column whose path is lit, never a parameter of the request.
  columnId: idField("columnId", null, { filter: false }),
  // Remembered when the person steps, not when a filter change takes over a link: "Show in the picture" says 0 on one side.
  upstream: { ...numberChoiceField("upstream", "upstream", LINEAGE_DEPTHS, 3), ownChangeOnly: true },
  downstream: { ...numberChoiceField("downstream", "downstream", LINEAGE_DEPTHS, 3), ownChangeOnly: true },
  // Tables of a focused picture whose own sources (results) go one step further. Never remembered: opening one is not stepping.
  upstreamOfId: idListField("upstreamOfId", LINEAGE_MAX_OPENED),
  downstreamOfId: idListField("downstreamOfId", LINEAGE_MAX_OPENED),
  // The view, the level and the ends are not remembered, so the screen opens with the picture and a link says exactly what it
  // shows. Not `explicit`: with nothing remembered, a default left out is the default for every reader.
  view: { ...viewChoiceField("view", null, ["picture", "paths"], "picture"), explicit: false },
  level: { ...viewChoiceField("level", null, ["TABLE", "COLUMN"], "TABLE"), explicit: false },
  fromId: idField("fromId", null, { filter: false }),
  toId: idField("toId", null, { filter: false }),
  // The paths' own: only the listed paths with something to check. The browser's, never a parameter of the request; not remembered.
  toCheckOnly: { ...viewFlagField("toCheckOnly", null), explicit: false },
  // What colours the picture. The browser's own: never a parameter of the request. Remembered when the person chooses it, not when
  // a filter change takes over a link; a copied link says it, also when there is no colouring.
  colorBy: { ...viewChoiceField("colorBy", "colorBy", COLOURINGS, "none"), ownChangeOnly: true },
  // The classification it follows. Not `classification`, which is the list filter of other pages.
  colorClassification: { ...keyField("colorClassification", "colorClassification"), ownChangeOnly: true },
};

/** The list of results to check: one classification, the database of the result, and which of its lists. */
export const CHECK_FIELDS = {
  // One key, as the API takes one. A filter of this list, unlike the same kind of value on the picture, which colours it.
  classification: {
    ...keyField("classification", "filter.classification"),
    filter: true,
    api: (value: string | null) => ({ classification: value ?? undefined }),
  },
  databaseId: idField("databaseId", "filter.databaseId"),
  // Its control stands above the list, so that the decisions are found.
  state: { ...requiredChoiceField("state", "filter.state", LINEAGE_CHECK_STATES), outsideDrawer: true },
};

/** The owners to decide: the database of the asset, and which of the two lists. */
export const OWNER_QUESTION_FIELDS = {
  databaseId: idField("databaseId", "filter.databaseId"),
  // Its control stands above the list, so that the kept ones are found.
  state: { ...requiredChoiceField("state", "filter.state", OWNER_QUESTION_STATES), outsideDrawer: true },
};

/** The explorer's search is not remembered. */
export const EXPLORER_FIELDS = { q: textField("q", null) };
export const DUPLICATE_FIELDS = { q: textField("q", "filter.q"), databaseId: idField("databaseId", "filter.databaseId") };

/** A momentary narrowing of a list: saved filters do not keep it. */
const unsaved = <T>(field: Field<T>): Field<T> => ({ ...field, saved: false });

export const SUGGESTION_FIELDS = {
  q: textField("q", "filter.q"),
  status: requiredChoiceField("status", "filter.status", SUGGESTION_STATUSES),
  kind: choiceField<SuggestionKind>("kind", "filter.kind", SUGGESTION_KINDS),
  condition: choiceField<SuggestionCondition>("condition", "filter.condition", SUGGESTION_CONDITIONS),
  databaseId: idField("databaseId", "filter.databaseId"),
  schemaId: idField("schemaId", "filter.schemaId"),
  // The pins and the line of the graph are drill-downs of the moment, standing above "Decide all": saved filters leave them out.
  table: unsaved(pinField("tableId", "filter.table")),
  asset: unsaved(pinField("assetId", "filter.asset")),
  client: unsaved(pinField("clientId", "filter.client")),
  // The suggested links behind one line of the graph (`utils/viewLinks.ts` `suggestedLinksLink`): the two ends are ids, the names are
  // the API's. Not remembered: they are about one line, and what the person remembers for the list is not.
  linkFrom: unsaved(pinField("linkFromId", null)),
  linkTo: unsaved(pinField("linkToId", null)),
  linkKind: unsaved(choiceField<LinkKind>("linkKind", null, LINK_KINDS)),
  linkAction: unsaved(choiceField<SuggestedLinkAction>("linkAction", null, SUGGESTED_LINK_ACTIONS)),
  sort: sortField(["path", "createdAt", "decidedAt"] as const, "path"),
};

/** A schema belongs to one database: one that has none, or is of another, is no filter. */
export function withoutOrphanSchema<V extends { databaseId: number | null; schemaId: number | null }>(values: V): V {
  return values.databaseId === null && values.schemaId !== null ? { ...values, schemaId: null } : values;
}

/**
 * Tables are opened around a focus: without one there are none. A classification is followed by the colouring by classification
 * only, so a link that says another colouring does not get the reader's remembered key into its address.
 */
export function normalizeLineage<
  V extends {
    focusId: number | null;
    upstreamOfId: number[];
    downstreamOfId: number[];
    colorBy: string;
    colorClassification: string | null;
  },
>(values: V): V {
  let next = values;
  if (next.focusId === null && next.upstreamOfId.length + next.downstreamOfId.length > 0) {
    next = { ...next, upstreamOfId: [], downstreamOfId: [] };
  }
  if (next.colorBy !== "classification" && next.colorClassification !== null) next = { ...next, colorClassification: null };
  return next;
}

/**
 * A link to a page that opens with exactly these filters (the others at their defaults), whatever the person remembers there.
 * `full` says the view's own state too, also at its default, as a copied link does; a list of keys says only those fields so.
 */
export function viewLink<F extends FieldSet>(path: string, fields: F, filters: Partial<Values<F>> = {}, full: boolean | string[] = false): string {
  const values = Object.fromEntries(Object.entries(fields).map(([key, field]) => [key, field.initial])) as Values<F>;
  Object.assign(values, filters);
  return `${path}${buildSearch(new URLSearchParams(), fields, values, isRemembered(fields), full)}`;
}
