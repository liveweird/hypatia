import type { QueryClient } from "@tanstack/react-query";
import { OWNERS_KEY } from "../api/owners";

/** What an owner created, edited or deleted changes: the list, which every picker and the admin page read, and the assets that show it. */
export function invalidateAfterOwnerChange(queryClient: QueryClient) {
  return Promise.all([OWNERS_KEY, ["assets"]].map((queryKey) => queryClient.invalidateQueries({ queryKey })));
}
