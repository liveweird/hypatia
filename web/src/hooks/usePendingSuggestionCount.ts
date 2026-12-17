import { useQuery } from "@tanstack/react-query";
import { countPendingSuggestions } from "../api/suggestions";

/** The query-key prefix of everything about suggestions: a decision invalidates it, and the count with it. */
export const SUGGESTIONS_KEY = "suggestions";

const REFRESH_MS = 60_000;

/**
 * How many suggestions wait for a decision, for the badge in the navigation and the banner of the overview. Refetched every minute
 * while the tab is visible (react-query stops the interval in a hidden tab) and after any decision. It is a hint, never an error:
 * until it is known, and when it cannot be fetched, the count is zero and nothing is shown.
 */
export function usePendingSuggestionCount(): number {
  const { data } = useQuery({
    queryKey: [SUGGESTIONS_KEY, "pendingCount"],
    queryFn: countPendingSuggestions,
    refetchInterval: REFRESH_MS,
    staleTime: REFRESH_MS / 2,
  });
  return data ?? 0;
}
