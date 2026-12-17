import { useQuery } from "@tanstack/react-query";
import { OWNERS_KEY, listOwners } from "../api/owners";

/** The list of owners every picker, filter and the admin page share: one cache entry. */
export function useOwners(enabled = true) {
  return useQuery({ queryKey: OWNERS_KEY, queryFn: listOwners, enabled });
}
