import { useEffect, useRef } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { TOADIE_ENTITIES_KEY, TOADIE_KEY, getToadie, type ToadieReading } from "../api/toadie";

/** How often the state is asked again while a reading runs, and while a screen that shows it is just open. */
const RUNNING_POLL_MS = 2_000;
const IDLE_POLL_MS = 30_000;

/**
 * The state of the server's reading of Toadie, `undefined` while it is being read. The same cache entry as `useToadieAddress`, so a
 * screen that needs both sends one request; only this look at it is polled, while such a screen is open. While reading is switched
 * off nothing is polled: the state is read again when a screen that shows it is opened or returned to, and at once after an
 * administrator saves the connection.
 */
export function useToadieReading(): ToadieReading | undefined {
  return useQuery({
    queryKey: TOADIE_KEY,
    queryFn: getToadie,
    select: (settings) => settings.reading,
    staleTime: IDLE_POLL_MS / 2,
    refetchInterval: (query) => {
      const reading = query.state.data?.reading;
      if (!reading?.enabled) return false;
      return reading.running ? RUNNING_POLL_MS : IDLE_POLL_MS;
    },
  }).data;
}

/**
 * Whether the server reads Toadie, `undefined` while that is being asked: what only a reading fills (the owners to decide) is offered
 * only then. Not polled, unlike `useToadieReading`: the shell asks it on every page.
 */
export function useToadieRead(): boolean | undefined {
  return useQuery({ queryKey: TOADIE_KEY, queryFn: getToadie, staleTime: IDLE_POLL_MS, select: (settings) => settings.reading.enabled }).data;
}

/**
 * What is worked out from the server's copy of Toadie: the names in the references of assets and on the page of an entity, the owner
 * that Toadie's teams give an asset, which any view of assets can show, and the search.
 */
const OF_THE_COPY = [["assets"], TOADIE_ENTITIES_KEY] as const;

/**
 * Reads what comes of the copy again when a later reading succeeded while the screen is open (`lastSuccessAt` moved), so that no
 * name and no owner stays old: an owner changes without a new revision of its asset. Only what is on screen is asked for at once;
 * what is typed and where the keyboard is stay.
 */
export function useFollowReading(lastSuccessAt: number | null): void {
  const queryClient = useQueryClient();
  const seen = useRef(lastSuccessAt);
  useEffect(() => {
    if (seen.current === lastSuccessAt) return;
    seen.current = lastSuccessAt;
    for (const queryKey of OF_THE_COPY) void queryClient.invalidateQueries({ queryKey });
  }, [lastSuccessAt, queryClient]);
}
