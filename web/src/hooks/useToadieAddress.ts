import { useQuery } from "@tanstack/react-query";
import { getToadie } from "../api/toadie";

/**
 * Where links into Toadie start, or null where the deployment sets none (and `undefined` while that is being read). What says
 * something about Toadie (the card, the filter) is drawn only where there is an address. One cache entry, for good: it is set at deploy time.
 */
export function useToadieAddress(): string | null | undefined {
  const settings = useQuery({ queryKey: ["toadie"], queryFn: getToadie, staleTime: Infinity });
  return settings.data === undefined ? undefined : settings.data.browserUrl;
}
