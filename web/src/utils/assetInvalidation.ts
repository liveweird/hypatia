import type { QueryClient } from "@tanstack/react-query";
import { ApiError } from "../api/http";

/** What a change to an asset (its metadata, a link, a duplicate mark) changes: every asset view, the graph and the totals. */
export function invalidateAfterAssetChange(queryClient: QueryClient) {
  return Promise.all(["assets", "graph", "overview"].map((key) => queryClient.invalidateQueries({ queryKey: [key] })));
}

/** The answers that say that what is on screen is not so any more: what was asked for is gone, or cannot be as it was shown. */
const REFUSALS_OF_THE_STALE = new Set([400, 404, 409]);

/** After a change that the server refused because of what is there now, that is read again; after any other failure nothing is. */
export async function invalidateAfterRefusal(queryClient: QueryClient, error: unknown) {
  if (error instanceof ApiError && REFUSALS_OF_THE_STALE.has(error.status)) await invalidateAfterAssetChange(queryClient);
}
