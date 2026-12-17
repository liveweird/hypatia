import type { QueryClient } from "@tanstack/react-query";
import { OWNERS_KEY } from "../api/owners";

/** What an owner created, edited or deleted changes: the list, which every picker and the admin page read. */
export function invalidateAfterOwnerChange(queryClient: QueryClient) {
  return queryClient.invalidateQueries({ queryKey: OWNERS_KEY });
}
