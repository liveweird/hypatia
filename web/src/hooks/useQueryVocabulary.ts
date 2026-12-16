import { useQuery } from "@tanstack/react-query";
import { getQueryVocabulary, QUERY_VOCABULARY_KEY } from "../api/queries";

/**
 * What a query may name. The labels, properties and relationship types are fixed for a server version, but the values
 * offered for a classification are the live classification keys: the entry is kept for the session and refreshed when a
 * classification is created, edited or deleted (`invalidateAfterClassificationChange`).
 */
export function useQueryVocabulary() {
  return useQuery({ queryKey: QUERY_VOCABULARY_KEY, queryFn: getQueryVocabulary, staleTime: Infinity });
}
