import { useEffect } from "react";
import { Alert, Select, Stack } from "@mantine/core";
import { IconCopyOff } from "@tabler/icons-react";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { listDuplicateCandidates } from "../api/assets";
import { listDatabases } from "../api/databases";
import ClearableTextInput from "../components/ClearableTextInput";
import DuplicateGroup from "../components/DuplicateGroup";
import EmptyState from "../components/EmptyState";
import FilterPanel from "../components/FilterPanel";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import { useAskedWithFilter } from "../hooks/useAskedWithFilter";
import { useLastPageFallback, usePagedSort } from "../hooks/usePagedSort";
import { FILTER_TEXT_MAX_LENGTH } from "../hooks/useStoredState";
import { useSettledData } from "../hooks/useSettledData";
import { useViewFilters } from "../hooks/useViewFilters";
import { DUPLICATE_FIELDS } from "../utils/filterFields";
import { loadErrorMessage } from "../utils/saveError";

const SETTINGS_KEY = "duplicates";

export default function Duplicates() {
  const { t } = useTranslation();
  const filterState = useViewFilters(SETTINGS_KEY, DUPLICATE_FIELDS);
  const { values, applied, set, drop } = filterState;
  const debouncedQ = applied.q;
  const databaseId = applied.databaseId;
  // The server orders the groups (largest first); the hook is used for its page, page size and reset-on-filter behaviour.
  const { page, setPage, pageSize, setPageSize } = usePagedSort<"name">("name", [debouncedQ, databaseId], {
    key: SETTINGS_KEY,
    sortFields: ["name"],
  });

  const databases = useQuery({
    queryKey: ["databases", "options"],
    queryFn: () => listDatabases({ page: 1, pageSize: 100, sort: "name" }),
  });
  const { data, isLoading, isError, error, isPlaceholderData } = useQuery({
    queryKey: ["assets", "duplicateGroups", page, pageSize, debouncedQ, databaseId],
    queryFn: () =>
      listDuplicateCandidates({ page, pageSize, q: debouncedQ || undefined, databaseId: databaseId ?? undefined }),
    placeholderData: keepPreviousData,
  });

  useLastPageFallback(data, { page, pageSize, setPage });
  // A database an address brought and the catalog does not have is no filter: nobody could see or undo it.
  const databaseList = useSettledData(databases, databaseId === null ? "" : String(databaseId), (list) => list.items.some((item) => item.id === databaseId));
  const databaseGone =
    filterState.fromAddress && databaseId !== null && databaseList !== undefined && databaseList.total <= databaseList.items.length && !databaseList.items.some((d) => d.id === databaseId);
  useEffect(() => {
    if (databaseGone) drop({ databaseId: null });
    // drop is a new function at every render; what decides is whether the id is gone.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [databaseGone]);
  const askedWithFilter = useAskedWithFilter(debouncedQ !== "" || databaseId !== null, isPlaceholderData);

  return (
    <Stack gap="md">
      <PageHeader title={t("assets.duplicates.title")} description={t("assets.duplicates.how")} />

      <FilterPanel activeFilterCount={filterState.activeCount} storageKey={SETTINGS_KEY} link={filterState.link}>
        <ClearableTextInput
          label={t("assets.duplicates.filterText")}
          value={values.q}
          onChange={(q) => set({ q })}
          clearLabel={t("assets.duplicates.clearText")}
          maxLength={FILTER_TEXT_MAX_LENGTH}
        />
        <Select
          label={t("catalog.kind.DATABASE")}
          placeholder={t("common.state.any")}
          data={(databases.data?.items ?? []).map((d) => ({ value: String(d.id), label: d.name }))}
          value={values.databaseId === null ? null : String(values.databaseId)}
          onChange={(value) => set({ databaseId: value === null ? null : Number(value) })}
          searchable
          clearable
        />
      </FilterPanel>

      {isError && (
        <Alert color="red" variant="light" title={t("assets.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}

      {isLoading && !data ? (
        <LoadingBlock />
      ) : data && data.items.length > 0 ? (
        <Stack gap="md">
          {data.items.map((group) => (
            <DuplicateGroup key={`${group.name}\u0000${group.dataType}`} group={group} />
          ))}
        </Stack>
      ) : !isError ? (
        <EmptyState icon={IconCopyOff} label={t(askedWithFilter ? "assets.duplicates.noMatches" : "assets.duplicates.empty")} />
      ) : null}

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
