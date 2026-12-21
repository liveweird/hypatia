import { useState } from "react";
import { Alert, Select, Stack } from "@mantine/core";
import { useDebouncedValue } from "@mantine/hooks";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { LINK_KINDS, listAssets, type AssetState, type LinkKind } from "../api/assets";
import { useAssetFilters } from "../hooks/useAssetFilters";
import { useAskedWithFilter } from "../hooks/useAskedWithFilter";
import { useWaitingSuggestionCounts } from "../hooks/useWaitingSuggestionCounts";
import { useLastPageFallback, usePagedSort } from "../hooks/usePagedSort";
import { FILTER_TEXT_MAX_LENGTH, isFilterText, isOneOfOrNull, useStoredState } from "../hooks/useStoredState";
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
 * decides the columns, the settings namespace and the filters only columns have.
 */
export default function AssetListView({ kind }: { kind: "TABLE" | "COLUMN" }) {
  const { t } = useTranslation();
  const isColumns = kind === "COLUMN";
  const settingsKey = isColumns ? "columns" : "tables";
  const title = t(isColumns ? "assets.columns.title" : "assets.tables.title");

  const filterState = useAssetFilters(settingsKey);
  const [state, setState] = useStoredState<AssetState | null>(
    `${settingsKey}.filter.state`,
    null,
    isOneOfOrNull<AssetState>(["ACTIVE", "REMOVED"]),
  );
  const [dataType, setDataType] = useStoredState(`${settingsKey}.filter.dataType`, "", isFilterText);
  const [linked, setLinked] = useStoredState<LinkKind | null>(
    `${settingsKey}.filter.linked`,
    null,
    isOneOfOrNull(LINK_KINDS),
  );
  // The one filter that asks what waits: for these two lists only, never the graph's (it is not in `useAssetFilters`, which the graph shares).
  const [waitingChoice, setWaitingChoice] = useStoredState<"yes" | "no" | null>(
    `${settingsKey}.filter.waitingSuggestions`,
    null,
    isOneOfOrNull(["yes", "no"]),
  );
  const [debouncedDataType] = useDebouncedValue(dataType.trim(), 300);
  const removedOnly = state === "REMOVED";
  const extraFilters = {
    state: removedOnly ? "REMOVED" : undefined,
    dataType: isColumns ? debouncedDataType || undefined : undefined,
    linked: isColumns ? (linked ?? undefined) : undefined,
    hasWaitingSuggestions: waitingChoice === null ? undefined : waitingChoice === "yes",
  } as const;
  const extraActive =
    (removedOnly ? 1 : 0) + (isColumns ? (dataType.trim() ? 1 : 0) + (linked ? 1 : 0) : 0) + (waitingChoice === null ? 0 : 1);

  const scope = JSON.stringify([kind, filterState.filters, extraFilters]);
  const { page, setPage, pageSize, setPageSize, sortField, sortDir, sortParam, toggleSort } = usePagedSort<AssetSortField>(
    "path",
    [scope],
    { key: settingsKey, sortFields: SORT_FIELDS[kind] },
  );

  const { data, isLoading, isError, error, isPlaceholderData } = useQuery({
    queryKey: ["assets", "list", kind, page, pageSize, sortParam, filterState.filters, extraFilters],
    queryFn: () =>
      listAssets({ page, pageSize, sort: sortParam, kind, ...filterState.filters, ...extraFilters }),
    placeholderData: keepPreviousData,
  });

  useLastPageFallback(data, { page, pageSize, setPage });
  // A hint about the rows on the page, asked apart from the list: a failure shows no badge and never the list's error.
  const waiting = useWaitingSuggestionCounts((data?.items ?? []).map((row) => row.id));
  // The text of an empty list follows the filters its answer was asked with, not the box: see `useAskedWithFilter`. The default
  // state (the assets still in their database) is no filter, which is why the unfiltered text says "active".
  const askedWithFilter = useAskedWithFilter(
    Object.values({ ...filterState.filters, ...extraFilters }).some((value) => value !== undefined),
    isPlaceholderData,
  );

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
        showTableType={!isColumns}
        extraActive={extraActive}
        onClearExtra={() => {
          setState(null);
          setDataType("");
          setLinked(null);
          setWaitingChoice(null);
        }}
      >
        <Select
          label={t("assets.filter.state")}
          data={[
            { value: "ACTIVE", label: t("assets.filter.stateActive") },
            { value: "REMOVED", label: t("catalog.state.REMOVED") },
          ]}
          value={state ?? "ACTIVE"}
          onChange={(value) => setState(value === "REMOVED" ? "REMOVED" : null)}
          allowDeselect={false}
        />
        <Select
          label={t("assets.filter.waiting")}
          placeholder={t("common.state.any")}
          data={[
            { value: "yes", label: t("assets.filter.waitingYes") },
            { value: "no", label: t("assets.filter.waitingNo") },
          ]}
          value={waitingChoice}
          onChange={(value) => setWaitingChoice(value === "yes" || value === "no" ? value : null)}
          clearable
        />
        {isColumns && (
          <>
            <ClearableTextInput
              label={t("assets.filter.dataType")}
              value={dataType}
              onChange={setDataType}
              clearLabel={t("assets.filter.clearDataType")}
              maxLength={FILTER_TEXT_MAX_LENGTH}
            />
            <Select
              label={t("assets.filter.linked")}
              placeholder={t("common.state.any")}
              data={LINK_KINDS.map((k) => ({ value: k, label: t(`catalog.link.${k}`) }))}
              value={linked}
              onChange={(value) => setLinked(LINK_KINDS.find((k) => k === value) ?? null)}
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
