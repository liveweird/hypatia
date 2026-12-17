import type { QueryClient } from "@tanstack/react-query";

/** What a change to an asset (its metadata, a link, a duplicate mark) changes: every asset view, the graph and the totals. */
export function invalidateAfterAssetChange(queryClient: QueryClient) {
  return Promise.all(["assets", "graph", "overview"].map((key) => queryClient.invalidateQueries({ queryKey: [key] })));
}
