import { useQuery } from "@tanstack/react-query";
import { TOADIE_KEY, getToadie } from "../api/toadie";

/**
 * Where links into Toadie start, or null where the deployment sets none (and `undefined` while that is being read). What says
 * something about Toadie (the card, the filter) is drawn only where there is an address. Read for good: it is set at deploy time.
 */
export function useToadieAddress(): string | null | undefined {
  return useQuery({ queryKey: TOADIE_KEY, queryFn: getToadie, staleTime: Infinity, select: (settings) => settings.browserUrl }).data;
}
