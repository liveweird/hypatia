import type { QueryClient } from "@tanstack/react-query";

/** What a finished schema import can change: the databases themselves, every asset view, the graph and the totals. */
export function invalidateAfterImport(queryClient: QueryClient) {
  return Promise.all(
    ["databases", "assets", "graph", "overview"].map((key) => queryClient.invalidateQueries({ queryKey: [key] })),
  );
}
