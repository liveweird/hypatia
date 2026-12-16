import { useQuery } from "@tanstack/react-query";
import type { Asset } from "../api/assets";
import { listSuggestions } from "../api/suggestions";

/** The most suggestions the asset page lists; the rest are on the suggestions page. */
export const ASSET_SUGGESTION_LIMIT = 20;

/**
 * The suggestions that wait about this asset, or end at it when they are links, in the order of the list. Any asset can be a subject,
 * a database as well (an agent annotates it by its path). The query is part of the
 * asset's own (`assets` prefix) and not of the suggestions area: every hand edit of the asset or its links on its page, and every
 * decision, already refreshes it, and a suggestion is judged against exactly that. It is a hint, never an error: until it is known,
 * and when it cannot be fetched, there is nothing to show.
 */
export function useAssetSuggestions(asset: Pick<Asset, "id" | "state">) {
  return useQuery({
    queryKey: ["assets", "suggestions", asset.id],
    queryFn: () => listSuggestions({ status: "PENDING", assetId: asset.id, page: 1, pageSize: ASSET_SUGGESTION_LIMIT, sort: "path" }),
    // An asset that is gone from its database says nothing about them (the page is quiet about it, and asks nothing).
    enabled: asset.state === "ACTIVE",
  });
}
