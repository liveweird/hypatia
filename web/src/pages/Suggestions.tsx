import { useEffect } from "react";
import { Alert, Stack } from "@mantine/core";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { listSuggestions } from "../api/suggestions";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import SuggestionFilterPanel from "../components/SuggestionFilterPanel";
import SuggestionsTable, { type SuggestionSortField } from "../components/SuggestionsTable";
import { SUGGESTIONS_KEY } from "../hooks/usePendingSuggestionCount";
import { useLastPageFallback, usePagedSort } from "../hooks/usePagedSort";
import { SUGGESTIONS_SETTINGS_KEY, useSuggestionFilters } from "../hooks/useSuggestionFilters";
import { loadErrorMessage } from "../utils/saveError";

const SORT_FIELDS: readonly SuggestionSortField[] = ["path", "createdAt", "decidedAt"];

/**
 * What agents suggested, for a person to look at: the waiting ones by default, grouped by table and in the order of the catalog.
 * Filters, paging and sort live in the browser, the answer is the server's.
 */
export default function Suggestions() {
  const { t } = useTranslation();
  const state = useSuggestionFilters();
  const { filters } = state;
  const paging = usePagedSort<SuggestionSortField>("path", [JSON.stringify(filters)], {
    key: SUGGESTIONS_SETTINGS_KEY,
    sortFields: SORT_FIELDS,
  });
  const { page, setPage, pageSize, setPageSize, toggleSort } = paging;

  // Only what has been decided has a decision time to order by, and what waits has none: it is never ordered by it, whatever the
  // browser remembered or however the status changed (the banner on the overview forgets the status, not the sort). The list
  // is asked for in place by path at once, and the remembered sort is put right after.
  const noDecisionYet = filters.status === "PENDING" && paging.sortField === "decidedAt";
  const sortField = noDecisionYet ? "path" : paging.sortField;
  const sortDir = noDecisionYet ? "asc" : paging.sortDir;
  const sortParam = noDecisionYet ? "path" : paging.sortParam;
  useEffect(() => {
    if (noDecisionYet) toggleSort("path");
    // eslint-disable-next-line react-hooks/exhaustive-deps -- toggleSort is a new function at every render
  }, [noDecisionYet]);

  const { data, isLoading, isError, error } = useQuery({
    queryKey: [SUGGESTIONS_KEY, "list", page, pageSize, sortParam, filters],
    queryFn: () => listSuggestions({ page, pageSize, sort: sortParam, ...filters }),
    placeholderData: keepPreviousData,
  });

  useLastPageFallback(data, { page, pageSize, setPage });

  return (
    <Stack gap="md">
      <PageHeader
        title={t("suggestions.title")}
        description={t("suggestions.description", {
          read: t("integration.scopeRead"),
          write: t("integration.scopeWrite"),
          trusted: t("integration.scopeTrusted"),
        })}
      />

      <SuggestionFilterPanel state={state} />

      {isError && (
        <Alert color="red" variant="light" title={t("suggestions.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}

      <SuggestionsTable
        label={t("suggestions.title")}
        rows={data?.items}
        isLoading={isLoading && !data}
        isError={isError}
        status={filters.status}
        filtered={state.narrowed > 0}
        sort={{ field: sortField, dir: sortDir, onToggle: toggleSort }}
        onOnlyTable={(table) => state.setTable({ id: table.id, label: table.path })}
        onOnlyKey={(key) => state.setClient({ id: key.id, label: key.name })}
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
