import { useEffect } from "react";
import { useQuery } from "@tanstack/react-query";
import { listDatabases } from "../api/databases";
import { useSettledData } from "./useSettledData";

// The filters of a list of what waits for a decision (the results to check, the owners to decide).

/** What a filter of the address or of memory names and the catalog no longer has is dropped: nobody could see or undo it. */
export function useDropGone(gone: boolean, drop: () => void) {
  useEffect(() => {
    if (gone) drop();
    // drop is a new function at every render; what decides is whether the value is gone.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [gone]);
}

/** The choices of the database filter. [applied] is what the list is asked with; [onGone] is told when the catalog has it no longer. */
export function useDatabaseFilter(applied: number | null, onGone: () => void): { value: string; label: string }[] {
  const databases = useQuery({
    queryKey: ["databases", "options"],
    queryFn: () => listDatabases({ page: 1, pageSize: 100, sort: "name" }),
  });
  const catalog = useSettledData(databases, applied === null ? "" : String(applied), (list) => list.items.some((d) => d.id === applied));
  // Only the whole list says that a database is not in it.
  const gone =
    applied !== null && catalog !== undefined && catalog.total <= catalog.items.length && catalog.items.every((d) => d.id !== applied);
  useDropGone(gone, onGone);
  return (databases.data?.items ?? []).map((d) => ({ value: String(d.id), label: d.name }));
}
