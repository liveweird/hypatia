import type { ParseKeys } from "i18next";
import type { ToadieHold, ToadieProblem } from "../api/toadie";

/** Why a reading of Toadie waits for an administrator, in words. */
export const TOADIE_HOLD_LABELS: Record<ToadieHold, ParseKeys> = {
  REVISION_WENT_BACK: "assets.toadie.reading.hold.REVISION_WENT_BACK",
  SOURCE_IS_ANOTHER: "assets.toadie.reading.hold.SOURCE_IS_ANOTHER",
};

/** Why the last attempt failed, in words; the two problems that are also holds are said as the holds are. */
export const TOADIE_PROBLEM_LABELS: Record<ToadieProblem, ParseKeys> = {
  ...TOADIE_HOLD_LABELS,
  AUTHENTICATION_FAILED: "assets.toadie.reading.problem.AUTHENTICATION_FAILED",
  RATE_LIMITED: "assets.toadie.reading.problem.RATE_LIMITED",
  UPSTREAM_UNAVAILABLE: "assets.toadie.reading.problem.UPSTREAM_UNAVAILABLE",
  TIMEOUT: "assets.toadie.reading.problem.TIMEOUT",
  GRAPHQL_ERROR: "assets.toadie.reading.problem.GRAPHQL_ERROR",
  INVALID_RESPONSE: "assets.toadie.reading.problem.INVALID_RESPONSE",
  SOURCE_CHANGED: "assets.toadie.reading.problem.SOURCE_CHANGED",
  LIMIT_EXCEEDED: "assets.toadie.reading.problem.LIMIT_EXCEEDED",
  INTERNAL_FAILURE: "assets.toadie.reading.problem.INTERNAL_FAILURE",
};
