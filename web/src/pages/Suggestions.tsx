import { useEffect, useRef, useState } from "react";
import { Alert, Box, Button, Group, Stack, Text } from "@mantine/core";
import type { ParseKeys } from "i18next";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { listSuggestions, type Suggestion } from "../api/suggestions";
import ConfirmActionModal from "../components/ConfirmActionModal";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import SuggestionBulkBar from "../components/SuggestionBulkBar";
import SuggestionDecideAllDialog from "../components/SuggestionDecideAllDialog";
import SuggestionDecisionModal, { type DecisionModal } from "../components/SuggestionDecisionModal";
import SuggestionDecisionReport from "../components/SuggestionDecisionReport";
import SuggestionFilterPanel from "../components/SuggestionFilterPanel";
import SuggestionMailSwitch from "../components/SuggestionMailSwitch";
import SuggestionShortcutsModal from "../components/SuggestionShortcutsModal";
import SuggestionsTable, { type SuggestionRowCommand, type SuggestionSortField } from "../components/SuggestionsTable";
import { SUGGESTIONS_KEY } from "../hooks/usePendingSuggestionCount";
import { useDecideAll } from "../hooks/useDecideAll";
import { useLastPageFallback, usePagedSort } from "../hooks/usePagedSort";
import { useReturnFocus } from "../hooks/useReturnFocus";
import { useSuggestionDecisions } from "../hooks/useSuggestionDecisions";
import { reopenIsOver, reopenRefusal, useSuggestionReopen } from "../hooks/useSuggestionReopen";
import { useSuggestionSelection } from "../hooks/useSuggestionSelection";
import { SUGGESTIONS_SETTINGS_KEY, useSuggestionFilters } from "../hooks/useSuggestionFilters";
import { useTextDisclosure } from "../hooks/useTextDisclosure";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { canEdit, canForce, isReady } from "../utils/suggestionRules";
import type { DecisionKind, RunResult } from "../hooks/useSuggestionDecisions";

const SORT_FIELDS: readonly SuggestionSortField[] = ["path", "createdAt", "decidedAt"];

type Modal = DecisionModal | { kind: "help" };

/**
 * What agents suggested, for a person to look at and decide on: the waiting ones by default, grouped by table and in the order of the
 * catalog. Filters, paging and sort live in the browser, the answer is the server's. Rows are ticked into a selection that belongs to
 * the filter set; approving, rejecting and the rest of what a person may do with one go through the decisions of
 * `useSuggestionDecisions`, which send only the ids of rows that were ticked, or (`useDecideAll`) that were loaded and counted in
 * the dialog of "decide all found". A rejected one can be reopened, one at a time, behind a confirmation (`useSuggestionReopen`).
 */
export default function Suggestions() {
  const { t, i18n } = useTranslation();
  const state = useSuggestionFilters();
  const { filters } = state;
  const scope = JSON.stringify(filters);
  // The sort order is one of the view's own state (in the address and remembered with the filters), and what waits is never ordered
  // by a decision time, whatever was remembered or written in an address: `useSuggestionFilters` sets that back.
  const paging = usePagedSort<SuggestionSortField>(
    "path",
    [scope],
    { key: SUGGESTIONS_SETTINGS_KEY, sortFields: SORT_FIELDS },
    { value: state.sort, change: state.setSort },
  );
  const { page, setPage, pageSize, setPageSize, toggleSort, sortField, sortDir, sortParam } = paging;

  const { data, isLoading, isError, error, isPlaceholderData } = useQuery({
    queryKey: [SUGGESTIONS_KEY, "list", page, pageSize, sortParam, filters],
    queryFn: () => listSuggestions({ page, pageSize, sort: sortParam, ...filters }),
    placeholderData: keepPreviousData,
  });

  useLastPageFallback(data, { page, pageSize, setPage });

  const waiting = filters.status === "PENDING";
  const items = data?.items;
  // While the rows of another filter set (or another page) are kept on screen until the new ones arrive, they are a picture: nothing
  // that is done to them would be a decision about what the person sees now.
  const stale = isPlaceholderData;
  const selection = useSuggestionSelection({
    scope,
    listKey: `${page}:${pageSize}:${sortParam}`,
    rows: waiting && !stale ? items : undefined,
  });
  const disclosure = useTextDisclosure();
  const [modal, setModal] = useState<Modal | null>(null);
  // The modals are mounted only while open, so Mantine cannot hand the focus back when they close: the page does, to what had it.
  const returnFocus = useReturnFocus();
  const openModal = (next: Modal) => {
    returnFocus.remember();
    setModal(next);
  };
  // A decision made from a button or the bar removes the element that had the focus: the report takes it. One made with a key
  // leaves the focus to the list, which moves it to the next row.
  const [reportFocus, setReportFocus] = useState(true);
  // What a key could not do, said where a screen reader is already listening.
  const [notice, setNotice] = useState<ParseKeys | null>(null);
  // What was asked leaves the selection, the skipped as well as the decided: the report names the skipped with their links, and a
  // selection that still held them would say "nothing is ready" under a list that was just dealt with.
  const decisions = useSuggestionDecisions((decided, left) => selection.remove([...decided, ...left]));
  const { clearError } = decisions;
  const decideAll = useDecideAll(decisions);
  // A reopened row leaves the list, and its button with it: the list takes the focus.
  const list = useRef<HTMLDivElement>(null);
  const reopen = useSuggestionReopen(() => list.current?.focus());
  const locked = decisions.busy || stale || decideAll.active || state.resolving;

  // Another filter set on screen (a link, back, forward): what was opened about the one before is not about this list any more.
  // A run that is going is not touched: it is about the rows it loaded and counted, and ends in its own report.
  useEffect(() => {
    // eslint-disable-next-line react-hooks/set-state-in-effect -- a dialog about another filter set is closed when the set changes
    setModal(null);
    decideAll.close();
    reopen.cancelDelete();
    // eslint-disable-next-line react-hooks/exhaustive-deps -- only a change of the filter set counts
  }, [scope]);
  // A key that is pinned is named by the rows of the list, which say whom they are from (an administrator is told by the API when no row does).
  const { learnKeys } = state;
  useEffect(() => {
    learnKeys(items);
    // eslint-disable-next-line react-hooks/exhaustive-deps -- learnKeys is a new function at every render
  }, [items]);

  /** `decided`: the dialog's own decision made the report that is on screen, which is then where the focus goes if its row is gone. */
  const closeModal = (decided: boolean) => {
    setModal(null);
    clearError();
    // What had the focus may be gone (a row that was decided): then the report has it, when this very decision made it from a
    // button, and else the row that is the list's stop of the keyboard.
    returnFocus.restore(
      () =>
        (decided && reportFocus ? document.querySelector<HTMLElement>("[data-report]") : null) ??
        document.querySelector<HTMLElement>('tr[data-row-id][tabindex="0"]'),
    );
  };

  /** Decide all that the filters on screen find: loads them first, asks, and only then decides the rows that were loaded. */
  // The filters are the debounced set: while typed text is not applied yet, what the list shows is not what the box says, and the
  // run would be about the old text.
  const typing = state.typing;
  const openDecideAll = () => {
    if (locked || typing) return;
    setNotice(null);
    clearError();
    returnFocus.remember();
    void decideAll.start({
      filters,
      table: state.table,
      asset: state.asset,
      client: state.client,
      linkFrom: state.linkFrom,
      linkTo: state.linkTo,
    });
  };
  const closeDecideAll = () => {
    decideAll.close();
    returnFocus.restore(() => document.querySelector<HTMLElement>('tr[data-row-id][tabindex="0"]'));
  };
  const runDecideAll = async (kind: DecisionKind, reason: string | null) => {
    setReportFocus(true);
    clearError();
    const result: RunResult | null = await decideAll.run(kind, reason);
    // A report was made (a run that ended, stopped or failed): it is the news, so it has the focus, not the button that opened this.
    if (result && result.outcome !== "refused") {
      returnFocus.restore(() => document.querySelector<HTMLElement>("[data-report]"), true);
    }
  };

  const pageIds = new Set(stale ? [] : (items ?? []).map((row) => row.id));
  /** Only a row of the list that is on screen now can be ticked or decided on: never one of an earlier page or another filter. */
  const live = (row: Suggestion) => !stale && pageIds.has(row.id);

  const selected = selection.selected;
  const approveRows = async (rows: ReadonlyArray<Suggestion>, focus: boolean) => {
    setReportFocus(focus);
    await decisions.decide("approve", rows);
  };
  const rejectRows = (rows: ReadonlyArray<Suggestion>, focus: boolean) => {
    setReportFocus(focus);
    clearError();
    openModal({ kind: "reject", rows });
  };
  const askApprove = (row: Suggestion, mode: "force" | "edit"): boolean => {
    const allowed = mode === "edit" ? canEdit(row) && (isReady(row) || canForce(row)) : canForce(row);
    if (allowed) openModal({ kind: "approve", row, mode });
    return allowed;
  };

  function onCommand(command: SuggestionRowCommand, row: Suggestion, via: "key" | "button") {
    if (locked || !live(row)) return;
    setNotice(null);
    clearError();
    // A button is about its row. A key is about the selection when the focused row is in it, and about the row alone when it is not:
    // a person who ticked rows and then moved on must not approve them by a press that is aimed at another row.
    const useSelection = via === "key" && selection.has(row.id);
    const rows = useSelection ? selected : [row];
    const focus = via === "button";
    setReportFocus(focus);
    switch (command) {
      case "help":
        return openModal({ kind: "help" });
      case "approve":
        if (rows.some(isReady)) return void approveRows(rows, focus);
        // The same conditions as the button: nothing ready sends nothing, and says so.
        if (!useSelection && askApprove(row, "force")) return;
        return setNotice(useSelection ? "suggestions.notice.nothingReady" : "suggestions.notice.cannotApprove");
      case "reject":
        return rejectRows(rows, focus);
      case "edit":
        if (!askApprove(row, "edit")) setNotice("suggestions.notice.cannotEdit");
        return;
      case "force":
        askApprove(row, "force");
        return;
    }
  }

  const toggle = (row: Suggestion) => {
    if (locked || !live(row)) return;
    setNotice(null);
    clearError();
    selection.toggle(row);
  };
  const toggleMany = (picked: ReadonlyArray<Suggestion>, on: boolean) => {
    if (locked) return;
    setNotice(null);
    clearError();
    selection.set(picked.filter(live), on);
  };

  const decisionFailed = decisions.error !== null && modal?.kind !== "reject";
  // The region that announces a report or a notice is in the page before either is, or the first one would be missed.
  const announced = notice !== null || decisions.report !== null;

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

      {/* The region is in the page before anything is said in it: a status that appears with its text is easily missed. */}
      <div role="status" aria-live="polite" style={announced ? undefined : { marginTop: "calc(-1 * var(--mantine-spacing-md))" }}>
        {notice !== null && (
          <Alert color="orange" variant="light" py={6} role="note" mb="md" withCloseButton closeButtonLabel={t("suggestions.report.dismiss")} onClose={() => setNotice(null)}>
            {t(notice)}
          </Alert>
        )}
        {decisions.report && (
          <SuggestionDecisionReport report={decisions.report} focus={reportFocus} onDismiss={decisions.dismissReport} />
        )}
      </div>

      {selected.length > 0 && waiting && (
        <SuggestionBulkBar
          rows={selected}
          pageIds={stale ? null : pageIds}
          wasOpened={disclosure.wasOpened}
          full={selection.full || selection.refused}
          busy={locked}
          onApprove={() => {
            setNotice(null);
            clearError();
            void approveRows(selected, true);
          }}
          onReject={() => {
            setNotice(null);
            rejectRows(selected, true);
          }}
          onClear={() => {
            clearError();
            selection.clear();
          }}
          onUnselect={(rows) => toggleMany(rows, false)}
          onOpen={disclosure.openAll}
        />
      )}

      {decisionFailed && (
        <Alert color="red" variant="light" title={t("suggestions.decide.failedTitle")} withCloseButton closeButtonLabel={t("suggestions.report.dismiss")} onClose={clearError}>
          {saveErrorMessage(decisions.error, t, { failedStatus: "common.error.saveFailedStatus", failed: "common.error.saveFailedNetwork" })}{" "}
          {t("suggestions.decide.kept")}
        </Alert>
      )}

      {isError && (
        <Alert color="red" variant="light" title={t("suggestions.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}

      {waiting && (
        <Group gap="xs" justify="space-between">
          <Group gap="xs">
            <Text size="xs" c="dimmed">
              {t("suggestions.keys.hint")}
            </Text>
            <Button size="compact-xs" variant="subtle" color="gray" onClick={() => openModal({ kind: "help" })}>
              {t("suggestions.keys.show")}
            </Button>
          </Group>
          {/* More are found than this page holds: they can all be decided, after they were loaded and counted. */}
          {data && data.total > data.items.length && (
            <Button size="xs" variant="light" onClick={openDecideAll} disabled={locked || typing}>
              {t("suggestions.all.open", { formatted: data.total.toLocaleString(i18n.language) })}
            </Button>
          )}
        </Group>
      )}

      <Box ref={list} tabIndex={-1} role="group" aria-label={t("suggestions.title")}>
        <SuggestionsTable
          label={t("suggestions.title")}
          rows={items}
          isLoading={isLoading && !data}
          isError={isError}
          status={filters.status}
          filtered={state.narrowed > 0}
          sort={{ field: sortField, dir: sortDir, onToggle: toggleSort }}
          isSelected={selection.has}
          onToggle={toggle}
          onToggleMany={toggleMany}
          busy={locked}
          stale={stale}
          disclosure={{ isOpen: disclosure.isOpen, setOpen: disclosure.setOpen }}
          onCommand={onCommand}
          onReopen={(row) => {
            if (!locked && live(row)) reopen.requestDelete(row);
          }}
          onOnlyTable={(table) => state.setTable({ id: table.id, label: table.path })}
          onOnlyKey={(key) => state.setClient({ id: key.id, label: key.name })}
        />
      </Box>

      <PaginationBar
        total={data?.total ?? 0}
        page={page}
        pageSize={pageSize}
        onPageChange={setPage}
        onPageSizeChange={setPageSize}
      />

      <SuggestionMailSwitch />

      <ConfirmActionModal
        opened={reopen.opened}
        onClose={() => {
          // A refusal may have taken the row, and the button that would have the focus again, off the list.
          if (reopen.mutation.isError) list.current?.focus();
          reopen.cancelDelete();
        }}
        title={t("suggestions.reopen.title")}
        message={t("suggestions.reopen.body")}
        cancelLabel={t("common.action.cancel")}
        confirmLabel={t("suggestions.reopen.confirm")}
        confirmColor="hypatia"
        onConfirm={reopen.confirmDelete}
        loading={reopen.mutation.isPending}
        // A suggestion that is gone, waits already or was rejected again cannot be reopened by a second press.
        confirmDisabled={reopenIsOver(reopen.mutation.error)}
        error={
          reopen.mutation.isError
            ? { title: t("suggestions.reopen.failedTitle"), message: reopenRefusal(reopen.mutation.error, t) }
            : null
        }
      />

      {decideAll.phase && (
        <SuggestionDecideAllDialog
          phase={decideAll.phase}
          wasOpened={disclosure.wasOpened}
          onClose={closeDecideAll}
          onApprove={() => void runDecideAll("approve", null)}
          onReject={(reason) => void runDecideAll("reject", reason)}
          onRefusalEdited={decideAll.clearRefusal}
          onStop={decideAll.stop}
        />
      )}
      {modal && modal.kind !== "help" && <SuggestionDecisionModal modal={modal} decisions={decisions} onClose={closeModal} />}
      {modal?.kind === "help" && <SuggestionShortcutsModal onClose={() => closeModal(false)} />}
    </Stack>
  );
}
