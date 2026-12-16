// What agents suggest, for a person to approve or reject. Reading only for now: the decisions come with their own wrappers.

import { buildQuery, jsonRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type Suggestion = Schemas["SuggestionResponse"];
export type SuggestionPage = Schemas["SuggestionPage"];
export type SuggestionStatus = Schemas["SuggestionStatus"];
export type SuggestionKind = Schemas["SuggestionKind"];
export type SuggestionAction = Schemas["SuggestionAction"];
export type SuggestionCondition = Schemas["SuggestionCondition"];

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
