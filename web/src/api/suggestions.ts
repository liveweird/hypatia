// What agents suggest, for a person to approve or reject.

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

/** The most suggestions one decision takes. */
export const DECISION_LIMIT = 500;
/** The longest reason for a rejection, in characters. */
export const REASON_MAX = 500;

export const SUGGESTION_STATUSES: ReadonlyArray<SuggestionStatus> = ["PENDING", "APPROVED", "REJECTED", "OBSOLETE"];
export const SUGGESTION_KINDS: ReadonlyArray<SuggestionKind> = [
  "DESCRIPTION",
  "ORIGIN",
  "ORIGIN_NOTE",
  "CLASSIFICATION",
  "LINK",
];
export const SUGGESTION_CONDITIONS: ReadonlyArray<SuggestionCondition> = [
  "OK",
  "ASSET_REMOVED",
  "CLASSIFICATION_GONE",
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

/**
 * The text of a suggestion that a reviewer has to read to decide on it: the description or origin note it would set, or the note of
 * a link it would add. Null when it carries none (a classification, an origin, a clearing).
 */
export function decidingText(suggestion: Suggestion): string | null {
  const { kind, action, text } = suggestion;
  const sets = action === "SET" && (kind === "DESCRIPTION" || kind === "ORIGIN_NOTE");
  return sets || kind === "LINK" ? text : null;
}
