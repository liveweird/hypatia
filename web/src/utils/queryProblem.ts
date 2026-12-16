// The diagnostics a refused query carries on its `400` problem body.

import { ApiError } from "../api/http";
import type { QueryDiagnostic } from "./queryDiagnostics";

/** The refusal's diagnostics, or an empty list when `error` is not a refused query. */
export function queryProblemDiagnostics(error: unknown): QueryDiagnostic[] {
  if (!(error instanceof ApiError) || error.status !== 400) return [];
  const diagnostics = (error.body as { diagnostics?: unknown } | null)?.diagnostics;
  if (!Array.isArray(diagnostics)) return [];
  return diagnostics.filter(
    (entry): entry is QueryDiagnostic => entry !== null && typeof entry === "object" && typeof entry.message === "string",
  );
}
