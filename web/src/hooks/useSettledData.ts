import { useEffect, useState } from "react";
import type { UseQueryResult } from "@tanstack/react-query";

/**
 * The data of a list query that may be held against a value ("this database is not in it"): only once the list was fetched
 * successfully AFTER that value came up. A list that is being fetched again, one cached before the value came up (a database
 * imported a minute ago is not in it) and one whose fetch failed say nothing, so a value is never judged gone from a stale list.
 *
 * `subject` is what is judged (an id, a key); when it changes the list is fetched again if it is older than that, and `""` is
 * nothing to judge, which asks for nothing. `has` says the list already has the subject: then there is nothing to doubt (a value
 * that the person picked from the very list on screen), and no list is fetched for it. Only a subject that the list lacks (one from
 * an address, or from memory) waits for a list fetched since.
 */
export function useSettledData<T>(query: Pick<UseQueryResult<T>, "data" | "isSuccess" | "isFetching" | "dataUpdatedAt" | "refetch">, subject: string, has?: (data: T) => boolean): T | undefined {
  const [seen, setSeen] = useState(subject);
  // When the subject came up. Adjusted while rendering, as the state it is derived from changes.
  const [since, setSince] = useState(() => Date.now());
  if (seen !== subject) {
    setSeen(subject);
    // eslint-disable-next-line react-hooks/purity -- as above
    setSince(Date.now());
  }
  const { data, isSuccess, isFetching, dataUpdatedAt, refetch } = query;
  const known = subject !== "" && isSuccess && data !== undefined && has?.(data) === true;
  const old = dataUpdatedAt < since && !known;
  useEffect(() => {
    if (subject !== "" && isSuccess && !isFetching && old) void refetch();
    // Only a new subject asks for a list again; what is fetched meanwhile is whatever the query itself decides.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [subject, since]);
  return isSuccess && !isFetching && !old ? data : undefined;
}
