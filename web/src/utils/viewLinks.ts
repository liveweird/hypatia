// The links of one page to a list that open it with exactly some filters. They are addresses (`utils/filterFields.ts` writes them), so
// they open in a new tab and for somebody who remembers other filters, and nothing is written into storage by a click. A pin carries
// its id only: its name is the API's to say.

import type { Asset, AssetKind } from "../api/assets";
import type { SuggestedGraphLine } from "../api/graph";
import {
  CHECK_FIELDS,
  DUPLICATE_FIELDS,
  LINEAGE_FIELDS,
  LIST_FIELDS,
  NO_OWNER,
  OWNER_QUESTION_FIELDS,
  SUGGESTION_FIELDS,
  viewLink,
} from "./filterFields";
import type { Values } from "./viewAddress";

/** The whole list of tables or columns, unfiltered, whatever the person remembers for it. */
export const unfilteredListLink = (path: "/tables" | "/columns") => viewLink(path, LIST_FIELDS);

export const unfilteredDuplicatesLink = () => viewLink("/duplicates", DUPLICATE_FIELDS);

/** The tables or columns that carry a classification. */
export const classifiedListLink = (path: "/tables" | "/columns", classificationKey: string) =>
  viewLink(path, LIST_FIELDS, { classification: [classificationKey] } satisfies Partial<Values<typeof LIST_FIELDS>>);

/** The tables nobody answers for. */
export const unownedTablesLink = () => viewLink("/tables", LIST_FIELDS, { owner: NO_OWNER });

/** What waits for a decision, whatever filters the person remembers (the status included: it defaults to waiting). */
export const waitingSuggestionsLink = () => viewLink("/suggestions", SUGGESTION_FIELDS);

/** The owners that wait for a decision, whatever filters the person remembers (the list included: it defaults to those to decide). */
export const openOwnerQuestionsLink = () => viewLink("/owner-questions", OWNER_QUESTION_FIELDS);

/** Everything suggested about an asset: the API finds it by either end of a link. */
export const suggestionsOfAssetLink = (asset: Pick<Asset, "id">) =>
  viewLink("/suggestions", SUGGESTION_FIELDS, { asset: { id: asset.id, label: "" } });

/** What an integration key suggested; a revoked key has its suggestions too. */
export const suggestionsOfKeyLink = (key: { id: number }) =>
  viewLink("/suggestions", SUGGESTION_FIELDS, { client: { id: key.id, label: "" } });

/** What waits for what is in a table (the table pin), or in a schema or a database (database, and schema). */
export function suggestionsBeneathLink(asset: Pick<Asset, "kind" | "id" | "databaseId">): string {
  if (asset.kind === "TABLE") return viewLink("/suggestions", SUGGESTION_FIELDS, { table: { id: asset.id, label: "" } });
  return viewLink("/suggestions", SUGGESTION_FIELDS, {
    databaseId: asset.databaseId,
    ...(asset.kind === "SCHEMA" ? { schemaId: asset.id } : {}),
  });
}

/**
 * The suggestions behind one line of the graph's suggested links: the ends, the kind and add or remove, nothing else (so the list
 * opens with exactly them whatever the person remembers, and its total is the number on the line). The ends carry their ids only.
 */
export const suggestedLinksLink = (line: Pick<SuggestedGraphLine, "sourceId" | "targetId" | "kind" | "action">) =>
  viewLink("/suggestions", SUGGESTION_FIELDS, {
    linkFrom: { id: line.sourceId, label: "" },
    linkTo: { id: line.targetId, label: "" },
    linkKind: line.kind,
    linkAction: line.action,
  });

/** The list of paths from a table, or from one column at the level of columns: everywhere its data ends up. */
export const pathsFromLink = (asset: { id: number; kind: AssetKind }) =>
  viewLink("/lineage", LINEAGE_FIELDS, { view: "paths", fromId: asset.id, level: asset.kind === "COLUMN" ? "COLUMN" : "TABLE" });

/**
 * The picture around one end of a path, deep enough to hold it: the first table with that many steps towards the results, or (where
 * only the end of the data was asked for, `onlyTo`) the last with that many towards the sources. A column at that end has its own
 * path lit. Both numbers of steps are said even at their default, or the reader's remembered ones would cut the path. Nothing is
 * said of the colouring, so the picture is coloured as the reader remembers it.
 */
export function lineagePictureLink(nodes: ReadonlyArray<{ table: { id: number }; column: { id: number } | null }>, onlyTo: boolean): string {
  const end = onlyTo ? nodes[nodes.length - 1] : nodes[0];
  const steps = nodes.length - 1;
  return viewLink(
    "/lineage",
    LINEAGE_FIELDS,
    { focusId: end.table.id, columnId: end.column?.id ?? null, upstream: onlyTo ? steps : 0, downstream: onlyTo ? 0 : steps },
    ["upstream", "downstream"],
  );
}

/** The results to check of one classification across the catalog, whatever the person remembers for the list. */
export const resultsToCheckLink = (classificationKey: string) =>
  viewLink("/results-to-check", CHECK_FIELDS, { classification: classificationKey });

/**
 * The picture around a result's table, coloured by the classification it was listed for. Both numbers of steps are said, or a
 * reader who remembers none towards the sources would not see what the result is made from.
 */
export const checkPictureLink = (tableId: number, classificationKey: string) =>
  viewLink("/lineage", LINEAGE_FIELDS, { focusId: tableId, colorBy: "classification", colorClassification: classificationKey }, true);
