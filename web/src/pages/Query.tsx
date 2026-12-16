import { useState } from "react";
import { Alert, Button, Group, Stack, Text, Tooltip } from "@mantine/core";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { IconForms, IconPlayerPlay, IconSearchOff, IconTopologyStar3 } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { MAX_QUERY_LENGTH, runQuery, type SavedQuery } from "../api/queries";
import CatalogQueryEditor from "../components/CatalogQueryEditor";
import EmptyState from "../components/EmptyState";
import GuidedQueryModal from "../components/GuidedQueryModal";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import QueryReference from "../components/QueryReference";
import QueryResultsTable from "../components/QueryResultsTable";
import SavedQueries from "../components/SavedQueries";
import { queryProblemDiagnostics } from "../utils/queryProblem";
import { loadErrorMessage } from "../utils/saveError";

/** `⌘` where the platform says Mac, `Ctrl` elsewhere: what the editor's Mod-Enter resolves to. */
function modKeyLabel(): string {
  return typeof navigator !== "undefined" && /Mac/.test(navigator.platform) ? "⌘" : "Ctrl";
}

export default function Query() {
  const { t } = useTranslation();
  const [draft, setDraft] = useState("");
  const [selectedId, setSelectedId] = useState<number | null>(null);
  // The text the shown results answer: a run is explicit, so typing never refetches.
  const [submitted, setSubmitted] = useState<string | null>(null);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [building, setBuilding] = useState(false);

  const results = useQuery({
    queryKey: ["queries", "run", submitted, page, pageSize],
    queryFn: () => runQuery(submitted ?? "", page, pageSize),
    enabled: submitted !== null,
    placeholderData: keepPreviousData,
  });

  const canRun = draft.trim() !== "" && draft.length <= MAX_QUERY_LENGTH;
  function run() {
    if (!canRun) return;
    setSubmitted(draft);
    setPage(1);
  }
  const refused = submitted === draft ? queryProblemDiagnostics(results.error) : [];
  const failedWithoutDiagnostics = results.isError && queryProblemDiagnostics(results.error).length === 0;
  const pick = (saved: SavedQuery | null) => {
    setSelectedId(saved?.id ?? null);
    if (saved) setDraft(saved.query);
  };

  return (
    <Stack gap="md">
      <PageHeader title={t("queries.title")} description={t("queries.description")} />
      <SavedQueries draft={draft} selectedId={selectedId} onSelect={pick} />
      <CatalogQueryEditor
        value={draft}
        onChange={setDraft}
        onRun={run}
        refused={refused}
        ariaLabel={t("queries.editorLabel")}
        placeholder={t("queries.placeholder")}
        actions={
          <Tooltip label={t("queries.runHint", { key: modKeyLabel() })}>
            <Button leftSection={<IconPlayerPlay size={14} />} onClick={run} disabled={!canRun} loading={results.isFetching}>
              {t("queries.run")}
            </Button>
          </Tooltip>
        }
      />
      <Group gap="sm">
        <Button
          variant="default"
          size="xs"
          leftSection={<IconForms size={14} />}
          onClick={() => setBuilding(true)}
        >
          {t("queries.builder.open")}
        </Button>
        {draft.trim() === "" ? (
          <Button variant="default" size="xs" leftSection={<IconTopologyStar3 size={14} />} disabled>
            {t("queries.showAsGraph")}
          </Button>
        ) : (
          <Button
            component={RouterLink}
            to={`/graph?query=${encodeURIComponent(draft)}`}
            variant="default"
            size="xs"
            leftSection={<IconTopologyStar3 size={14} />}
          >
            {t("queries.showAsGraph")}
          </Button>
        )}
      </Group>
      <GuidedQueryModal opened={building} replaces={draft.trim() !== ""} onClose={() => setBuilding(false)} onUse={setDraft} />
      <QueryReference onUseExample={(query) => setDraft(query)} />
      {failedWithoutDiagnostics && (
        <Alert color="red" variant="light" title={t("queries.runFailed")}>
          {loadErrorMessage(results.error, t)}
        </Alert>
      )}
      {submitted === null && (
        <Text size="sm" c="dimmed">
          {t("queries.notRun")}
        </Text>
      )}
      {submitted !== null && results.isLoading && <LoadingBlock />}
      {results.data && results.data.total === 0 && <EmptyState icon={IconSearchOff} label={t("queries.empty")} />}
      {results.data && results.data.total > 0 && (
        <>
          <QueryResultsTable label={t("queries.results.title")} rows={results.data.items} />
          <PaginationBar
            total={results.data.total}
            page={page}
            pageSize={pageSize}
            onPageChange={setPage}
            onPageSizeChange={(size) => {
              setPageSize(size);
              setPage(1);
            }}
          />
        </>
      )}
    </Stack>
  );
}
