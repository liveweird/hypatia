// What agents suggest, for a person to approve or reject.

import { linkAsItIs } from "../utils/suggestionRules";
import { isCut } from "../utils/visibleText";
import type { LinkKind } from "./assets";
import { buildQuery, jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type Suggestion = Schemas["SuggestionResponse"];
export type SuggestionPage = Schemas["SuggestionPage"];
export type SuggestionStatus = Schemas["SuggestionStatus"];
export type SuggestionKind = Schemas["SuggestionKind"];
export type SuggestionAction = Schemas["SuggestionAction"];
export type SuggestionCondition = Schemas["SuggestionCondition"];
export type SuggestionDecision = Schemas["SuggestionDecisionResponse"];
export type SuggestionSkipReason = Schemas["SuggestionSkipReason"];
export type SuggestionApproveOneRequest = Schemas["SuggestionApproveOneRequest"];
export type SuggestionCounts = Schemas["SuggestionCounts"];
export type SuggestedLinkAction = Schemas["SuggestedLinkAction"];
export const SUGGESTED_LINK_ACTIONS: ReadonlyArray<SuggestedLinkAction> = ["ADD", "REMOVE"];

/** The most assets one question of counts names (the contract's; a page of a list is never more). */
export const COUNTED_ASSETS_LIMIT = 100;

/** The most suggestions one decision takes. */
export const DECISION_LIMIT = 500;
/** The longest reason for a rejection, in characters. */
export const REASON_MAX = 500;
/** The most rows one "decide all found" run takes: more than that needs another run. */
export const RUN_LIMIT = 2000;
/** The rows of one page while the run loads what the filters find: the contract's largest. */
export const FOUND_PAGE_SIZE = 100;

export const SUGGESTION_STATUSES: ReadonlyArray<SuggestionStatus> = ["PENDING", "APPROVED", "REJECTED", "OBSOLETE"];
export const SUGGESTION_KINDS: ReadonlyArray<SuggestionKind> = [
  "DESCRIPTION",
  "ORIGIN",
  "ORIGIN_NOTE",
  "CLASSIFICATION",
  "LINK",
  "OWNER",
  "REFERENCE",
];
export const SUGGESTION_CONDITIONS: ReadonlyArray<SuggestionCondition> = [
  "OK",
  "ASSET_REMOVED",
  "CLASSIFICATION_GONE",
  "OWNER_GONE",
  "LINK_GONE",
  "ALREADY_SO",
  "CHANGED_SINCE",
  "REJECTED_BEFORE",
  "RIVAL",
];

/** The filters of the list, named as the API's parameters. `condition` is only valid with the `PENDING` status. */
export type SuggestionFilters = {
  status: SuggestionStatus;
  kind?: SuggestionKind;
  condition?: SuggestionCondition;
  databaseId?: number;
  schemaId?: number;
  tableId?: number;
  /** Either end of a link, or the asset itself. */
  assetId?: number;
  clientId?: number;
  /**
   * The suggested links of one line of the graph: starting at or within `linkFromId`, ending at or within `linkToId` (a link without
   * a direction, either way), of this kind and proposing to add or to remove it. The total is the number on the line.
   */
  linkFromId?: number;
  linkToId?: number;
  linkKind?: LinkKind;
  linkAction?: SuggestedLinkAction;
  q?: string;
};

export type SuggestionListParams = SuggestionFilters & {
  page: number;
  pageSize: number;
  sort?: string;
};

export function listSuggestions(params: SuggestionListParams): Promise<SuggestionPage> {
  return jsonRequest(`/api/v1/suggestions?${buildQuery(params)}`);
}

/**
 * How many suggestions wait for a decision: the total of a page of one. It asks for the cheapest order (`id`), because only the total
 * is read, and the default order by place has to look at every row of the asset it sorts by.
 */
export async function countPendingSuggestions(): Promise<number> {
  const { total } = await listSuggestions({ status: "PENDING", page: 1, pageSize: 1, sort: "id" });
  return total;
}

/**
 * How many suggestions wait about each of these tables and columns (the badge of the lists): at most `COUNTED_ASSETS_LIMIT` ids; an
 * id that is none has no entry. The number is the total of the list of suggestions narrowed to that table or column.
 */
export function countSuggestionsAbout(ids: ReadonlyArray<number>): Promise<SuggestionCounts> {
  return jsonRequest(`/api/v1/suggestions/counts?${buildQuery({ assetId: ids.map(String) })}`);
}

/** Approves the suggestions with these ids (only what is ready is applied; the answer lists what was left). */
export function approveSuggestions(ids: ReadonlyArray<number>): Promise<SuggestionDecision> {
  return jsonRequest("/api/v1/suggestions/approve", { method: "POST", body: JSON.stringify({ ids }) });
}

/** Rejects the suggestions with these ids, with one optional reason that the agents read. */
export function rejectSuggestions(ids: ReadonlyArray<number>, reason: string | null): Promise<SuggestionDecision> {
  return jsonRequest("/api/v1/suggestions/reject", { method: "POST", body: JSON.stringify({ ids, reason }) });
}

/** Approves one suggestion, with another value than the agent's, or over what was written since (`force`, with `revision`). */
export function approveSuggestion(id: number, body: Partial<SuggestionApproveOneRequest>): Promise<void> {
  return voidRequest(`/api/v1/suggestions/${id}/approve`, { method: "POST", body: JSON.stringify(body) });
}

/** A suggestion that says when it was decided, as every decided one does. */
export type DecidedSuggestion = Suggestion & { decidedAt: number };

export function hasDecisionTime(suggestion: Suggestion): suggestion is DecidedSuggestion {
  return suggestion.decidedAt !== null;
}

/**
 * Makes a rejected suggestion wait again, under its id; who rejected it and why are not kept. `decidedAt` is the rejection as the
 * person saw it: a suggestion that was reopened and rejected again since is a `409` and stays rejected.
 */
export function reopenSuggestion(id: number, decidedAt: number): Promise<void> {
  return voidRequest(`/api/v1/suggestions/${id}/reopen`, { method: "POST", body: JSON.stringify({ decidedAt }) });
}

/**
 * The text of a suggestion that a reviewer has to read to decide on it: the description or origin note it would set, the note of
 * a reference to Toadie it would add, or the note of a link it would add or correct, and for a correction that clears a note the
 * note that would be deleted, as for a removal of a link or a reference, whose note goes with it. A correction also takes away the
 * note it replaces: where that one is cut off it is the answer, so a row counts as unread while either text is cut and not opened.
 * Null when it carries none (a classification, an origin, a clearing), and for a correction that leaves the note as it is, which no
 * row shows.
 */
export function decidingText(suggestion: Suggestion): string | null {
  const { kind, action, text } = suggestion;
  if (kind === "LINK" && action === "REMOVE") return linkAsItIs(suggestion)?.text ?? null;
  if (kind === "LINK" && action === "CHANGE") {
    const before = linkAsItIs(suggestion);
    if (before) {
      if (before.text === text) return null;
      return before.text !== null && isCut(before.text) ? before.text : (text ?? before.text);
    }
  }
  if (kind === "REFERENCE" && action === "REMOVE") return suggestion.current.text;
  const sets = action === "SET" && (kind === "DESCRIPTION" || kind === "ORIGIN_NOTE");
  const noted = kind === "LINK" || kind === "REFERENCE";
  return sets || noted ? text : null;
}

/** What a run found: the rows it loaded (oldest first) and how many the filters found when it began. */
export type FoundSuggestions = {
  rows: Suggestion[];
  /** The `total` of the first page: how many waited under the filters when the loading began. */
  total: number;
  /** More were found than `RUN_LIMIT` takes: how many of them the rows leave for another run. */
  more: number;
};

/**
 * Loads the rows the filters find, a page of `FOUND_PAGE_SIZE` after another in the order of `id`, deduplicated by id and at most
 * `RUN_LIMIT`. This only reads: what is decided later is the rows it returns, never the filter. A row that arrives while it loads
 * has a larger id and is not in it; one that slips through between two pages (the list moved) is simply not in it and stays waiting.
 * `isCancelled` is asked before every page; null comes back when it said yes.
 */
export async function loadFoundSuggestions(
  filters: SuggestionFilters,
  { isCancelled, onProgress }: { isCancelled: () => boolean; onProgress: (loaded: number, total: number) => void },
): Promise<FoundSuggestions | null> {
  const rows = new Map<number, Suggestion>();
  let total = 0;
  for (let page = 1; ; page++) {
    if (isCancelled()) return null;
    const answer = await listSuggestions({ ...filters, page, pageSize: FOUND_PAGE_SIZE, sort: "id" });
    if (isCancelled()) return null;
    if (page === 1) total = answer.total;
    for (const row of answer.items) if (rows.size < RUN_LIMIT) rows.set(row.id, row);
    onProgress(rows.size, Math.min(total, RUN_LIMIT));
    // The last page of what the first answer announced: whatever arrived since is for another run.
    if (answer.items.length < FOUND_PAGE_SIZE || rows.size >= RUN_LIMIT || page * FOUND_PAGE_SIZE >= total) break;
  }
  return { rows: [...rows.values()], total, more: rows.size >= RUN_LIMIT ? Math.max(0, total - rows.size) : 0 };
}
