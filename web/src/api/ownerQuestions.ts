// Which of an asset's two owners counts, where the one set by hand differs from Toadie's (`.claude/docs/catalog-model.md` "Owners to
// decide").

import { buildQuery, jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type OwnerQuestion = Schemas["OwnerQuestion"];
export type OwnerQuestionState = Schemas["OwnerQuestionState"];
/** The two owners as the person saw them: the server answers a `409` when they are others by now. */
export type OwnerQuestionPair = Schemas["OwnerQuestionAnswerRequest"];
/** Keep the hand-set owner, or clear it so that Toadie decides. */
export type OwnerAnswer = "keep" | "follow";

/** The problem type of a `409`: the asset's owners are no longer the two that were answered about, and nothing was changed. */
export const OWNER_QUESTION_CHANGED = "urn:hypatia:owner-question-changed";

/** What waits for an answer (the default), and what was answered with "keep". */
export const OWNER_QUESTION_STATES = ["OPEN", "KEPT"] as const satisfies readonly OwnerQuestionState[];

export type OwnerQuestionParams = { page?: number; pageSize?: number; state?: OwnerQuestionState; databaseId?: number };

export function listOwnerQuestions(params: OwnerQuestionParams): Promise<Schemas["AssetPage"]> {
  return jsonRequest(`/api/v1/owner-questions?${buildQuery(params)}`);
}

/** How many wait for an answer: the total of a page of one of the open list. */
export async function countOpenOwnerQuestions(): Promise<number> {
  const { total } = await listOwnerQuestions({ state: "OPEN", page: 1, pageSize: 1 });
  return total;
}

export function answerOwnerQuestion(assetId: number, answer: OwnerAnswer, pair: OwnerQuestionPair): Promise<void> {
  return voidRequest(`/api/v1/assets/${assetId}/owner-question/${answer}`, { method: "POST", body: JSON.stringify(pair) });
}
