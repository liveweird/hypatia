import type { QueryClient } from "@tanstack/react-query";
import { OWNERS_KEY } from "../api/owners";
import { QUERY_VOCABULARY_KEY } from "../api/queries";

/**
 * What an owner created, edited or deleted changes: the list, which every picker and the admin page read, the views that show
 * an owner (assets, graph) and the query vocabulary, which offers the live owner keys as values.
 */
export function invalidateAfterOwnerChange(queryClient: QueryClient) {
  return Promise.all(
    [OWNERS_KEY, ["assets"], ["graph"], QUERY_VOCABULARY_KEY].map((queryKey) => queryClient.invalidateQueries({ queryKey })),
  );
}
