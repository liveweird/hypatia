import { useEffect, useState } from "react";
import type { SortDir } from "../components/SortHeader";
import { readStoredJson, writeStoredJson } from "./useStoredState";

export const PAGE_SIZE_OPTIONS = [20, 40, 60] as const;
const DEFAULT_PAGE_SIZE = 20;

type StoredPaging<F extends string> = { sortField: F; sortDir: SortDir; pageSize: number };

// Persisted sort/pageSize for a view, validated against the view's sort whitelist so a stale
// stored field (e.g. after a column is removed) silently falls back to the defaults.
function readStoredPaging<F extends string>(
  key: string,
  sortFields: readonly F[],
): Partial<StoredPaging<F>> {
  const parsed = (readStoredJson(`${key}.paging`) ?? {}) as Partial<StoredPaging<F>>;
  return {
    sortField: sortFields.includes(parsed.sortField as F) ? (parsed.sortField as F) : undefined,
    sortDir: parsed.sortDir === "asc" || parsed.sortDir === "desc" ? parsed.sortDir : undefined,
    pageSize: (PAGE_SIZE_OPTIONS as readonly number[]).includes(parsed.pageSize as number)
      ? parsed.pageSize
      : undefined,
  };
}

type PagedSortPersist<F extends string> = {
  /** The view's settings namespace, e.g. "users". */
  key: string;
  /** Runtime whitelist of sortable fields — stored values outside it are discarded. */
  sortFields: readonly F[];
};

/** A sort order somebody else holds (the view's filters, which put it in the page's address): the hook then only asks for changes. */
type ControlledSort<F extends string> = { value: { field: F; dir: SortDir }; change: (next: { field: F; dir: SortDir }) => void };

export function usePagedSort<F extends string>(
  initialSortField: F,
  filterDeps: unknown[],
  persist?: PagedSortPersist<F>,
  controlled?: ControlledSort<F>,
) {
  // Read storage once (lazy initializer), not on every render.
  const [stored] = useState(() =>
    persist ? readStoredPaging(persist.key, persist.sortFields) : {},
  );
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState<number>(stored.pageSize ?? DEFAULT_PAGE_SIZE);
  const [ownField, setSortField] = useState<F>(stored.sortField ?? initialSortField);
  const [ownDir, setSortDir] = useState<SortDir>(stored.sortDir ?? "asc");
  const sortField = controlled ? controlled.value.field : ownField;
  const sortDir = controlled ? controlled.value.dir : ownDir;

  useEffect(() => {
    // eslint-disable-next-line react-hooks/set-state-in-effect -- reset to page 1 whenever a filter or the sort changes
    setPage(1);
    // eslint-disable-next-line react-hooks/exhaustive-deps -- filterDeps is intentionally spread
  }, [...filterDeps, sortField, sortDir]);

  const persistKey = persist?.key;
  const isControlled = controlled !== undefined;
  useEffect(() => {
    if (!persistKey) return;
    // A sort order that is held elsewhere is remembered there (and not by an address that merely brought it): only the size is ours.
    const written = isControlled ? { ...(readStoredJson(`${persistKey}.paging`) as object | undefined), pageSize } : { sortField, sortDir, pageSize };
    writeStoredJson(`${persistKey}.paging`, written);
  }, [persistKey, sortField, sortDir, pageSize, isControlled]);

  const sortParam = `${sortDir === "desc" ? "-" : ""}${sortField}`;

  function toggleSort(field: F) {
    const next = { field, dir: field === sortField && sortDir === "asc" ? ("desc" as const) : ("asc" as const) };
    if (controlled) {
      controlled.change(next);
      return;
    }
    setSortField(next.field);
    setSortDir(next.dir);
  }

  function changePageSize(size: number) {
    setPageSize(size);
    setPage(1);
  }

  return {
    page,
    setPage,
    pageSize,
    setPageSize: changePageSize,
    sortField,
    sortDir,
    sortParam,
    toggleSort,
  };
}

/**
 * A page past the end of a result set that has shrunk (rows deleted or filtered away elsewhere, a refresh after an import)
 * reads as an empty list although the list is not empty: when the loaded data has a total but no items on a page after the
 * first, go to the last page that has some. Call it with the list's query data next to its paging state.
 */
export function useLastPageFallback(
  data: { total: number; items: readonly unknown[] } | undefined,
  paging: { page: number; pageSize: number; setPage: (page: number) => void },
) {
  const { page, pageSize, setPage } = paging;
  const total = data?.total ?? 0;
  const pastTheEnd = data !== undefined && data.items.length === 0 && total > 0 && page > 1;
  useEffect(() => {
    if (pastTheEnd) setPage(Math.ceil(total / pageSize));
  }, [pastTheEnd, total, pageSize, setPage]);
}
