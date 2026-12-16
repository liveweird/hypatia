import type { QueryClient } from "@tanstack/react-query";
import { CLASSIFICATIONS_KEY } from "../api/classifications";
import { QUERY_VOCABULARY_KEY } from "../api/queries";

/**
 * What a classification created, edited or deleted changes: the registry, every view that shows classifications (assets,
 * graph, overview) and the query vocabulary, which offers the live classification keys as values.
 */
export function invalidateAfterClassificationChange(queryClient: QueryClient) {
  return Promise.all(
    [CLASSIFICATIONS_KEY, ["assets"], ["graph"], ["overview"], QUERY_VOCABULARY_KEY].map((queryKey) =>
      queryClient.invalidateQueries({ queryKey }),
    ),
  );
}
