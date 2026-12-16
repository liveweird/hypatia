import { describe, expect, test } from "vitest";
import { act, renderHook } from "@testing-library/react";
import { vi } from "vitest";
import { PAGE_SIZE_OPTIONS, useLastPageFallback, usePagedSort } from "./usePagedSort";

const SORT_FIELDS = ["name", "kind", "updatedAt"] as const;
type SortField = (typeof SORT_FIELDS)[number];

const PERSIST = { key: "testView", sortFields: SORT_FIELDS };
const STORAGE_KEY = "hypatia.viewSettings.testView.paging";

function renderPagedSort(deps: unknown[] = [""], persist?: typeof PERSIST) {
  return renderHook(({ filterDeps }) => usePagedSort<SortField>("name", filterDeps, persist), {
    initialProps: { filterDeps: deps },
  });
}

describe("usePagedSort", () => {
  test("initial state: page 1, default page size, initial field ascending", () => {
    const { result } = renderPagedSort();
    expect(result.current.page).toBe(1);
    expect(result.current.pageSize).toBe(20);
    expect(result.current.sortField).toBe("name");
    expect(result.current.sortDir).toBe("asc");
    expect(result.current.sortParam).toBe("name");
  });

  test("toggleSort on the active field cycles asc → desc → asc; sortParam prefixes '-' for desc", () => {
    const { result } = renderPagedSort();

    act(() => result.current.toggleSort("name"));
    expect(result.current.sortDir).toBe("desc");
    expect(result.current.sortParam).toBe("-name");

    act(() => result.current.toggleSort("name"));
    expect(result.current.sortDir).toBe("asc");
    expect(result.current.sortParam).toBe("name");
  });

  test("toggleSort on another field switches to it ascending", () => {
    const { result } = renderPagedSort();
    act(() => result.current.toggleSort("name")); // name desc
    act(() => result.current.toggleSort("kind"));
    expect(result.current.sortField).toBe("kind");
    expect(result.current.sortDir).toBe("asc");
    expect(result.current.sortParam).toBe("kind");
  });

  test("a filterDeps change resets the page to 1", () => {
    const { result, rerender } = renderPagedSort(["initial"]);
    act(() => result.current.setPage(3));
    expect(result.current.page).toBe(3);

    rerender({ filterDeps: ["changed"] });
    expect(result.current.page).toBe(1);
  });

  test("a sort change resets the page to 1", () => {
    const { result } = renderPagedSort();
    act(() => result.current.setPage(2));
    act(() => result.current.toggleSort("kind"));
    expect(result.current.page).toBe(1);
  });

  test("setPageSize changes the size and resets the page to 1", () => {
    const { result } = renderPagedSort();
    act(() => result.current.setPage(4));
    act(() => result.current.setPageSize(40));
    expect(result.current.pageSize).toBe(40);
    expect(result.current.page).toBe(1);
  });

  test("with persist, sort and page size are stored and restored on a fresh mount", () => {
    const { result } = renderPagedSort([""], PERSIST);
    act(() => result.current.toggleSort("updatedAt"));
    act(() => result.current.toggleSort("updatedAt")); // updatedAt desc
    act(() => result.current.setPageSize(60));

    expect(JSON.parse(localStorage.getItem(STORAGE_KEY)!)).toEqual({
      sortField: "updatedAt",
      sortDir: "desc",
      pageSize: 60,
    });

    const { result: remounted } = renderPagedSort([""], PERSIST);
    expect(remounted.current.sortField).toBe("updatedAt");
    expect(remounted.current.sortDir).toBe("desc");
    expect(remounted.current.pageSize).toBe(60);
    expect(remounted.current.sortParam).toBe("-updatedAt");
  });

  test("stale or invalid stored paging silently falls back to the defaults", () => {
    localStorage.setItem(
      STORAGE_KEY,
      JSON.stringify({ sortField: "removedColumn", sortDir: "sideways", pageSize: 33 }),
    );
    const { result } = renderPagedSort([""], PERSIST);
    expect(result.current.sortField).toBe("name");
    expect(result.current.sortDir).toBe("asc");
    expect(result.current.pageSize).toBe(20);
  });

  test("without persist nothing is written to storage", () => {
    const { result } = renderPagedSort([""]);
    act(() => result.current.toggleSort("kind"));
    expect(localStorage.getItem(STORAGE_KEY)).toBeNull();
  });

  test("PAGE_SIZE_OPTIONS is the 20/40/60 ladder", () => {
    expect(PAGE_SIZE_OPTIONS).toEqual([20, 40, 60]);
  });
});

describe("useLastPageFallback", () => {
  function renderFallback(initial: { data: { total: number; items: unknown[] } | undefined; page: number }) {
    const setPage = vi.fn();
    const view = renderHook(
      ({ data, page }) => useLastPageFallback(data, { page, pageSize: 20, setPage }),
      { initialProps: initial },
    );
    return { setPage, ...view };
  }

  test("a page past the end of a non-empty result set goes to the last page", () => {
    const { setPage } = renderFallback({ data: { total: 45, items: [] }, page: 5 });
    expect(setPage).toHaveBeenCalledExactlyOnceWith(3);
  });

  test("follows the data: nothing while loading or with items, the last page once the set has shrunk", () => {
    const { setPage, rerender } = renderFallback({ data: undefined, page: 4 });
    expect(setPage).not.toHaveBeenCalled();
    rerender({ data: { total: 90, items: [{}] }, page: 4 });
    expect(setPage).not.toHaveBeenCalled();
    rerender({ data: { total: 21, items: [] }, page: 4 });
    expect(setPage).toHaveBeenCalledExactlyOnceWith(2);
  });

  test("an empty result set and the first page are left alone", () => {
    const { setPage, rerender } = renderFallback({ data: { total: 0, items: [] }, page: 3 });
    expect(setPage).not.toHaveBeenCalled();
    rerender({ data: { total: 5, items: [] }, page: 1 });
    expect(setPage).not.toHaveBeenCalled();
  });
});
