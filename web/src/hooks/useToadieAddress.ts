import { useQuery } from "@tanstack/react-query";
import { TOADIE_KEY, getToadie } from "../api/toadie";

/** How long the address is taken as it was read: an administrator rarely changes it, and a save reads it again at once. */
const ADDRESS_GOOD_FOR_MS = 60_000;

/**
 * Where links into Toadie start, or null where none is set (and `undefined` while that is being read). What says something about
 * Toadie (the card, the filter) is drawn only where there is an address.
 */
export function useToadieAddress(): string | null | undefined {
  return useQuery({ queryKey: TOADIE_KEY, queryFn: getToadie, staleTime: ADDRESS_GOOD_FOR_MS, select: (settings) => settings.browserUrl }).data;
}
