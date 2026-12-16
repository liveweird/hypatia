import type { QueryClient } from "@tanstack/react-query";
import { SUGGESTIONS_KEY } from "../hooks/usePendingSuggestionCount";

/**
 * After suggestions were decided: the lists and the count of suggestions, and everything an approval may have changed (the assets
 * with their history, the graph, the overview).
 */
export function refreshAfterDecision(queryClient: QueryClient): Promise<unknown> {
  return Promise.all(
    [SUGGESTIONS_KEY, "assets", "graph", "overview"].map((key) => queryClient.invalidateQueries({ queryKey: [key] })),
  );
}
