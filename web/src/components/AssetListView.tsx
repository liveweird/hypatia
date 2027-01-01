import { useState } from "react";
import { Alert, Select, Stack } from "@mantine/core";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { LINK_KINDS, listAssets, type AssetListParams } from "../api/assets";
import { useAskedWithFilter } from "../hooks/useAskedWithFilter";
import { useWaitingSuggestionCounts } from "../hooks/useWaitingSuggestionCounts";
import { useLastPageFallback, usePagedSort } from "../hooks/usePagedSort";
import { FILTER_TEXT_MAX_LENGTH } from "../hooks/useStoredState";
import { useViewFilters } from "../hooks/useViewFilters";
import { LIST_FIELDS, normalizeList } from "../utils/filterFields";
import { loadErrorMessage } from "../utils/saveError";
import AssetBulkBar from "./AssetBulkBar";
import AssetFilterPanel from "./AssetFilterPanel";
import AssetsTable, { type AssetSortField } from "./AssetsTable";
import ClearableTextInput from "./ClearableTextInput";
import PageHeader from "./PageHeader";
import PaginationBar from "./PaginationBar";

const SORT_FIELDS: Record<"TABLE" | "COLUMN", readonly AssetSortField[]> = {
  TABLE: ["name", "path", "rowEstimate"],
  COLUMN: ["name", "path", "dataType", "byteLength"],
};
const NO_IDS: ReadonlySet<number> = new Set();

/**
 * The paged, sortable, filterable list behind the Tables and Columns pages, with row selection and the bulk bar. The kind
 * decides the columns, the settings namespace and the filters only columns have. Its filters and sort order are in the page's
 * address (`useViewFilters`, the fields are `LIST_FIELDS`); the page number and size are not.
 */
export default function AssetListView({ kind }: { kind: "TABLE" | "COLUMN" }) {
  const { t } = useTranslation();
  const isColumns = kind === "COLUMN";
  const settingsKey = isColumns ? "columns" : "tables";
  const title = t(isColumns ? "assets.columns.title" : "assets.tables.title");

  const filterState = useViewFilters(settingsKey, LIST_FIELDS, normalizeList(kind));
  const { values, set } = filterState;
  // Everything the list asks the API about, by the fields: the shared asset filters and the list's own (the removed ones, the data
  // type, the links, what waits). The graph does not take the last, which is why it has none of them.
  const filters = filterState.params<AssetListParams>();

  const scope = JSON.stringify([kind, filters]);
  const { page, setPage, pageSize, setPageSize, sortField, sortDir, sortParam, toggleSort } = usePagedSort<AssetSortField>(
    "path",
    [scope],
    { key: settingsKey, sortFields: SORT_FIELDS[kind] },
    { value: filterState.applied.sort, change: (sort) => set({ sort }) },
  );

  const { data, isLoading, isError, error, isPlaceholderData } = useQuery({
    queryKey: ["assets", "list", kind, page, pageSize, sortParam, filters],
    queryFn: () => listAssets({ page, pageSize, sort: sortParam, kind, ...filters }),
    placeholderData: keepPreviousData,
  });

  useLastPageFallback(data, { page, pageSize, setPage });
  // A hint about the rows on the page, asked apart from the list: a failure shows no badge and never the list's error.
  const waiting = useWaitingSuggestionCounts((data?.items ?? []).map((row) => row.id));
  // The text of an empty list follows the filters its answer was asked with, not the box: see `useAskedWithFilter`. The default
  // state (the assets still in their database) is no filter, which is why the unfiltered text says "active".
  const askedWithFilter = useAskedWithFilter(Object.keys(filters).length > 0, isPlaceholderData);

  // A selection belongs to the list it was made in: the rows of another filter are not on screen, so they must not be
  // changed unseen. Comparing the scope while rendering needs no effect.
  const [selection, setSelection] = useState<{ scope: string; ids: ReadonlySet<number> }>({ scope, ids: NO_IDS });
  const selected = selection.scope === scope ? selection.ids : NO_IDS;
  const setIds = (ids: ReadonlySet<number>) => setSelection({ scope, ids });

  return (
    <Stack gap="md">
      <PageHeader title={title} />

      <AssetFilterPanel
        state={filterState}
        storageKey={settingsKey}
        savedView={isColumns ? "COLUMNS" : "TABLES"}
        showTableType={!isColumns}
      >
        <Select
          label={t("assets.filter.state")}
          data={[
            { value: "ACTIVE", label: t("assets.filter.stateActive") },
            { value: "REMOVED", label: t("catalog.state.REMOVED") },
          ]}
          value={values.state ?? "ACTIVE"}
          onChange={(value) => set({ state: value === "REMOVED" ? "REMOVED" : null })}
          allowDeselect={false}
        />
        <Select
          label={t("assets.filter.waiting")}
          placeholder={t("common.state.any")}
          data={[
            { value: "yes", label: t("assets.filter.waitingYes") },
            { value: "no", label: t("assets.filter.waitingNo") },
          ]}
          value={values.waitingSuggestions}
          onChange={(value) => set({ waitingSuggestions: value === "yes" || value === "no" ? value : null })}
          clearable
        />
        {isColumns && (
          <>
            <ClearableTextInput
              label={t("assets.filter.dataType")}
              value={values.dataType}
              onChange={(dataType) => set({ dataType })}
              clearLabel={t("assets.filter.clearDataType")}
              maxLength={FILTER_TEXT_MAX_LENGTH}
            />
            <Select
              label={t("assets.filter.linked")}
              placeholder={t("common.state.any")}
              data={LINK_KINDS.map((k) => ({ value: k, label: t(`catalog.link.${k}`) }))}
              value={values.linked}
              onChange={(value) => set({ linked: LINK_KINDS.find((k) => k === value) ?? null })}
              clearable
            />
          </>
        )}
      </AssetFilterPanel>

      {selected.size > 0 && (
        <AssetBulkBar ids={[...selected]} kind={kind} onClear={() => setIds(NO_IDS)} onDone={() => setIds(NO_IDS)} />
      )}

      {isError && (
        <Alert color="red" variant="light" title={t("assets.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}

      <AssetsTable
        kind={kind}
        label={title}
        rows={data?.items}
        isLoading={isLoading && !data}
        isError={isError}
        emptyLabel={
          askedWithFilter
            ? t(isColumns ? "assets.columns.noMatches" : "assets.tables.noMatches")
            : t(isColumns ? "assets.columns.empty" : "assets.tables.empty")
        }
        waiting={waiting}
        sort={{ field: sortField, dir: sortDir, onToggle: toggleSort }}
        selection={{
          ids: selected,
          onToggle: (id) => {
            const next = new Set(selected);
            if (!next.delete(id)) next.add(id);
            setIds(next);
          },
          onTogglePage: (ids, select) => {
            const next = new Set(selected);
            for (const id of ids) {
              if (select) next.add(id);
              else next.delete(id);
            }
            setIds(next);
          },
        }}
      />

      <PaginationBar
        total={data?.total ?? 0}
        page={page}
        pageSize={pageSize}
        onPageChange={setPage}
        onPageSizeChange={setPageSize}
      />
    </Stack>
  );
}
