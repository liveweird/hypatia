import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { COUNTED_ASSETS_LIMIT, countSuggestionsAbout } from "../api/suggestions";

const NONE: ReadonlyMap<number, number> = new Map();

/**
 * How many suggestions wait about each of the tables or columns on the page (`ids`), for the badge of the lists. Only what waits is
 * in the map (a row with none is not in it). It is a hint and never an error: the query is separate from the list, so it never
 * blocks it, and until it is known, or when it cannot be fetched, the map is empty and no row says anything.
 *
 * The query is keyed under `assets`, like the asset page's own suggestions: a hand edit of an asset, which re-judges what waits, and
 * a decision both invalidate that prefix, and so refresh the badges. (A decision invalidates `suggestions` as well.)
 */
export function useWaitingSuggestionCounts(ids: ReadonlyArray<number>): ReadonlyMap<number, number> {
  const asked = [...new Set(ids)].sort((a, b) => a - b).slice(0, COUNTED_ASSETS_LIMIT);
  const { data } = useQuery({
    queryKey: ["assets", "suggestionCounts", asked],
    queryFn: () => countSuggestionsAbout(asked),
    enabled: asked.length > 0,
    // The rows of the next page are drawn without badges until their numbers come, never with the numbers of the page before.
    placeholderData: keepPreviousData,
    retry: false,
  });
  if (data === undefined) return NONE;
  const waiting = new Map<number, number>();
  for (const { assetId, pending } of data.items) {
    if (pending > 0 && asked.includes(assetId)) waiting.set(assetId, pending);
  }
  return waiting;
}
