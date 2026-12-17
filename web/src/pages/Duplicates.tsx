import { Alert, Select, Stack } from "@mantine/core";
import { useDebouncedValue } from "@mantine/hooks";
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
import { FILTER_TEXT_MAX_LENGTH, isFilterText, useStoredState } from "../hooks/useStoredState";
import { loadErrorMessage } from "../utils/saveError";

const SETTINGS_KEY = "duplicates";
const isIdOrNull = (value: unknown): value is number | null => value === null || Number.isInteger(value);

export default function Duplicates() {
  const { t } = useTranslation();
  const [q, setQ] = useStoredState(`${SETTINGS_KEY}.filter.q`, "", isFilterText);
  const [databaseId, setDatabaseId] = useStoredState<number | null>(`${SETTINGS_KEY}.filter.databaseId`, null, isIdOrNull);
  const [debouncedQ] = useDebouncedValue(q.trim(), 300);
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
  const askedWithFilter = useAskedWithFilter(debouncedQ !== "" || databaseId !== null, isPlaceholderData);

  return (
    <Stack gap="md">
      <PageHeader title={t("assets.duplicates.title")} description={t("assets.duplicates.how")} />

      <FilterPanel
        activeFilterCount={(q.trim() ? 1 : 0) + (databaseId !== null ? 1 : 0)}
        storageKey={SETTINGS_KEY}
      >
        <ClearableTextInput
          label={t("assets.duplicates.filterText")}
          value={q}
          onChange={setQ}
          clearLabel={t("assets.duplicates.clearText")}
          maxLength={FILTER_TEXT_MAX_LENGTH}
        />
        <Select
          label={t("catalog.kind.DATABASE")}
          placeholder={t("common.state.any")}
          data={(databases.data?.items ?? []).map((d) => ({ value: String(d.id), label: d.name }))}
          value={databaseId === null ? null : String(databaseId)}
          onChange={(value) => setDatabaseId(value === null ? null : Number(value))}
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
