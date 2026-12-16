import { useQueries } from "@tanstack/react-query";
import { listAssets, type Asset, type AssetKind } from "../api/assets";
import { pathKey } from "../utils/treeRows";

/** Children are asked for in pages of this size; a longer level ends in a "Show more" row. */
export const EXPLORER_PAGE_SIZE = 100;

const LEVELS: ReadonlyArray<AssetKind> = ["DATABASE", "SCHEMA", "TABLE", "COLUMN"];

/** The path key of a node: the ids from the database down, as `treeRows.pathKey` builds them. */
export function nodeKey(parentKey: string, id: number): string {
  return pathKey(parentKey, { id: String(id) });
}

/** The level of the nodes listed under a container: the root lists databases, a database's key has one id, and so on. */
function levelUnder(key: string): AssetKind | null {
  const depth = key === "" ? 0 : key.split("/").length - 1;
  return LEVELS[depth] ?? null;
}

export type ExplorerLevel = {
  items: Asset[];
  total: number;
  loading: boolean;
  failed: boolean;
};

/**
 * Loads what the explorer shows: the databases, and the next page(s) of every expanded node whose ancestors are all
 * expanded too. A level is identified by its path key alone, so a restored expansion loads without the parents being known.
 */
export function useExplorerChildren(expanded: ReadonlySet<string>, pages: Readonly<Record<string, number>>) {
  const containers = ["", ...[...expanded].filter((key) => levelUnder(key) !== null && ancestorsOpen(key, expanded))];
  const requests = containers.flatMap((key) =>
    Array.from({ length: pages[key] ?? 1 }, (_, index) => ({ key, page: index + 1 })),
  );
  const results = useQueries({
    queries: requests.map(({ key, page }) => {
      const kind = levelUnder(key);
      const parentId = key === "" ? undefined : Number(key.split("/").at(-1));
      return {
        queryKey: ["assets", "children", key, page],
        queryFn: () =>
          listAssets({
            page,
            pageSize: EXPLORER_PAGE_SIZE,
            sort: kind === "COLUMN" ? "position" : "name",
            kind: kind ?? "DATABASE",
            parentId,
          }),
      };
    }),
  });

  const levels = new Map<string, ExplorerLevel>();
  requests.forEach(({ key }, index) => {
    const result = results[index];
    const level = levels.get(key) ?? { items: [], total: 0, loading: false, failed: false };
    if (result.data) {
      level.items.push(...result.data.items);
      level.total = result.data.total;
    }
    level.loading ||= result.isPending;
    level.failed ||= result.isError;
    levels.set(key, level);
  });
  return levels;
}

function ancestorsOpen(key: string, expanded: ReadonlySet<string>): boolean {
  const cut = key.lastIndexOf("/");
  return cut <= 0 || expanded.has(key.slice(0, cut));
}
