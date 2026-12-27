// What is said when the server refuses one of the decisions about a result to check, wherever it was asked: in the picture or on
// the list. It brings nothing of the picture with it: the list's page loads it.

import type { ParseKeys, TFunction } from "i18next";
import { ApiError } from "../api/http";
import { ASSET_CLASSIFICATIONS_MAX } from "./limits";
import { saveErrorMessage } from "./saveError";

/** Each of the three decisions, by what the server can refuse it for. */
const REFUSALS = {
  mark: { notFound: "lineage.checks.markGone" },
  exempt: { notFound: "lineage.checks.exemptGone", conflict: "lineage.checks.exemptStale", invalid: "lineage.checks.exemptInvalid" },
  // Only clearing is refused with a conflict: the server is told to delete only what still says nothing.
  takeBack: { notFound: "lineage.checks.takeBackGone", conflict: "lineage.checks.clearStale" },
} satisfies Record<string, { notFound: ParseKeys; conflict?: ParseKeys; invalid?: ParseKeys }>;

export type Decided = keyof typeof REFUSALS;

export function decisionRefusal(error: unknown, t: TFunction, decision: Decided): string {
  // The one refusal that names a number: the most classifications an asset holds.
  if (decision === "mark" && error instanceof ApiError && error.status === 400) {
    return t("lineage.checks.markInvalid", { max: ASSET_CLASSIFICATIONS_MAX });
  }
  return saveErrorMessage(error, t, {
    ...REFUSALS[decision],
    failedStatus: "common.error.saveFailedStatus",
    failed: "common.error.saveFailedNetwork",
  });
}
