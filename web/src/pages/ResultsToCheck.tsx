import { useEffect, useLayoutEffect, useRef, useState, type ReactNode, type RefObject } from "react";
import { Alert, Box, Button, Checkbox, Group, SegmentedControl, Select, Stack, Table } from "@mantine/core";
import { IconChecks } from "@tabler/icons-react";
import { useQuery } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { CLASSIFICATIONS_KEY, listClassifications } from "../api/classifications";
import { listDatabases } from "../api/databases";
import { ApiError } from "../api/http";
import { LINEAGE_CHECK_STATES, listLineageChecks, type LineageCheck, type LineageCheckParams } from "../api/lineageChecks";
import ConfirmActionModal from "../components/ConfirmActionModal";
import DataTable from "../components/DataTable";
import EmptyState from "../components/EmptyState";
import FilterPanel from "../components/FilterPanel";
import LineageExemptionModal from "../components/LineageExemptionModal";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import ResultCheckRow from "../components/ResultCheckRow";
import ResultsBulkBar from "../components/ResultsBulkBar";
import { useAskedWithFilter } from "../hooks/useAskedWithFilter";
import { useRowFailures, type RowFailure } from "../hooks/useDecisionFailure";
import { focusIsLost, useFocusAfterRemoval } from "../hooks/useFocusAfterRemoval";
import { useCreateLineageExemption, useTakeBackLineageExemption } from "../hooks/useLineageExemptions";
import { useModalTarget } from "../hooks/useModalTarget";
import { useLastPageFallback, usePagedSort } from "../hooks/usePagedSort";
import { rowsOfMarked, useResultsBulk, useResultsSelection, type PickedResult } from "../hooks/useResultsBulk";
import { useSettledData } from "../hooks/useSettledData";
import { useViewFilters, type ViewFilters } from "../hooks/useViewFilters";
import { decisionRefusal, type Decided } from "../utils/decisionRefusal";
import { CHECK_FIELDS } from "../utils/filterFields";
import { loadErrorMessage } from "../utils/saveError";

const SETTINGS_KEY = "resultsToCheck";

/** A row is a pair of columns and a classification, and is called by the three. */
const pairId = (check: LineageCheck) => `${check.from.id}:${check.to.id}`;
const rowKey = (pair: string, classificationId: number) => `${pair}:${classificationId}`;
const keyOf = (check: LineageCheck) => rowKey(pairId(check), check.classification.id);
const failureKey = (failure: RowFailure) => rowKey(failure.pairId, failure.classificationId);

/** The row a dialog was opened for, as it was then, the order of the rows at that time and the button that was pressed. */
type Asked = { check: LineageCheck; was: ReadonlyArray<string>; opener: HTMLElement };

/** The filters that narrow the list, as far as they are chosen. */
type Narrowed = { classification: string | null; databaseId: number | null };

const rowsOf = (list: RefObject<HTMLElement | null>) => [...(list.current?.querySelectorAll<HTMLElement>("[data-row]") ?? [])];

/**
 * Where the keyboard goes as rows leave [list]: it never stays nowhere. From a row that has left it goes to the first row that was
 * after it and is still there, else to the last that was before it (on the link of its result, where a key press decides
 * nothing), and to the list itself when there is no row. Several rows may leave at once, so the order is remembered by the rows'
 * keys and not by places.
 */
function useRowFocus(list: RefObject<HTMLElement | null>) {
  /** What last had the keyboard in a row, the key of that row and the rows as they were in order. */
  const held = useRef<{ element: Element; key: string; was: ReadonlyArray<string> } | null>(null);
  const order = () => rowsOf(list).map((row) => row.dataset.row!);
  return {
    order,
    onFocus: (event: { target: Element }) => {
      const key = event.target.closest<HTMLElement>("[data-row]")?.dataset.row;
      held.current = key === undefined ? null : { element: event.target, key, was: order() };
    },
    /** To the row [key], or from where it was in the order [was] if it is not there. The rows of [leaving] are about to go. */
    focusFrom: (was: ReadonlyArray<string>, key: string, leaving: ReadonlyArray<string> = []) => {
      const there = new Map(rowsOf(list).filter((row) => !leaving.includes(row.dataset.row!)).map((row) => [row.dataset.row!, row]));
      const at = was.indexOf(key);
      const near = [...was.slice(at), ...was.slice(0, at).reverse()].find((other) => there.has(other));
      const row = near === undefined ? undefined : there.get(near);
      (row?.querySelector<HTMLElement>("a") ?? list.current)?.focus();
    },
    /** The row the keyboard was in, told once when what had it has left the page; until then the order is kept up with the list. */
    takeLeft: () => {
      const last = held.current;
      if (!last) return null;
      if (last.element.isConnected) {
        last.was = order();
        return null;
      }
      held.current = null;
      return last;
    },
  };
}

/** A row may leave with any new answer. Not while [dialogOpen]: the dialog has the keyboard, and whoever closes it says where it goes. */
function useFocusAfterRowLeft(rows: ReturnType<typeof useRowFocus>, dialogOpen: boolean) {
  useLayoutEffect(() => {
    if (dialogOpen) return;
    const left = rows.takeLeft();
    if (left && focusIsLost()) rows.focusFrom(left.was, left.key);
  });
}

/** What a filter of the address or of memory names and the catalog no longer has is dropped: nobody could see or undo it. */
function useDropGone(gone: boolean, drop: () => void) {
  useEffect(() => {
    if (gone) drop();
    // drop is a new function at every render; what decides is whether the value is gone.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [gone]);
}

/** Which of the three lists, and what narrows it. */
function CheckFilters({ state }: { state: ViewFilters<typeof CHECK_FIELDS> }) {
  const { t } = useTranslation();
  const { values, applied, set, drop } = state;
  const { classification, databaseId } = applied;
  const classifications = useQuery({ queryKey: CLASSIFICATIONS_KEY, queryFn: listClassifications });
  const databases = useQuery({
    queryKey: ["databases", "options"],
    queryFn: () => listDatabases({ page: 1, pageSize: 100, sort: "name" }),
  });
  const registry = useSettledData(classifications, classification ?? "", (list) => list.some((c) => c.key === classification));
  useDropGone(classification !== null && registry?.every((c) => c.key !== classification) === true, () => drop({ classification: null }));
  const catalog = useSettledData(databases, databaseId === null ? "" : String(databaseId), (list) => list.items.some((d) => d.id === databaseId));
  // Only the whole list says that a database is not in it.
  const databaseGone =
    databaseId !== null && catalog !== undefined && catalog.total <= catalog.items.length && catalog.items.every((d) => d.id !== databaseId);
  useDropGone(databaseGone, () => drop({ databaseId: null }));

  return (
    <>
      <Group>
        <SegmentedControl
          size="xs"
          aria-label={t("lineage.results.which")}
          value={values.state}
          onChange={(value) => set({ state: LINEAGE_CHECK_STATES.find((s) => s === value) ?? "TO_CHECK" })}
          data={[
            { value: "TO_CHECK", label: t("lineage.results.toCheck") },
            { value: "EXEMPT", label: t("lineage.results.decided") },
            { value: "SILENT", label: t("lineage.results.silent") },
          ]}
        />
      </Group>
      <FilterPanel activeFilterCount={state.activeCount} storageKey={SETTINGS_KEY} link={state.link}>
        <Select
          label={t("lineage.results.classification")}
          placeholder={t("common.state.any")}
          data={(classifications.data ?? []).map((c) => ({ value: c.key, label: c.name }))}
          value={values.classification}
          onChange={(value) => set({ classification: value })}
          searchable
          clearable
        />
        <Select
          label={t("lineage.results.database")}
          placeholder={t("common.state.any")}
          data={(databases.data?.items ?? []).map((d) => ({ value: String(d.id), label: d.name }))}
          value={values.databaseId === null ? null : String(values.databaseId)}
          onChange={(value) => set({ databaseId: value === null ? null : Number(value) })}
          searchable
          clearable
        />
      </FilterPanel>
    </>
  );
}

/** What a list that was chosen by these filters is told when it takes too long: only what is not chosen yet is advised. */
function tooSlow(t: TFunction, { classification, databaseId }: Narrowed) {
  if (classification !== null && databaseId !== null) return t("lineage.results.tooSlowNarrowed");
  if (classification !== null) return t("lineage.results.tooSlowAddDatabase");
  if (databaseId !== null) return t("lineage.results.tooSlowAddClassification");
  return t("lineage.results.tooSlow");
}

function loadRefusal(error: unknown, t: TFunction, narrowed: Narrowed) {
  if (error instanceof ApiError && error.status === 400) return tooSlow(t, narrowed);
  if (error instanceof ApiError && error.status === 429) return t("lineage.results.busy");
  return loadErrorMessage(error, t);
}

function LoadFailure({ error, narrowed, onRetry }: { error: unknown; narrowed: Narrowed; onRetry: () => void }) {
  const { t } = useTranslation();
  return (
    <Alert color="red" variant="light" title={t("lineage.results.loadFailed")}>
      <Stack gap="xs" align="flex-start">
        {loadRefusal(error, t, narrowed)}
        <Button size="compact-xs" variant="default" onClick={onRetry}>
          {t("lineage.paths.retry")}
        </Button>
      </Stack>
    </Alert>
  );
}

/** What failed for a row that is not on screen: nothing is lost because the row left. */
function FailuresElsewhere({ failures, onDismiss }: { failures: ReadonlyArray<RowFailure>; onDismiss: (failure: RowFailure) => void }) {
  const { t } = useTranslation();
  return failures.map((failure) => (
    <Alert
      key={failure.attempt}
      color="red"
      variant="light"
      title={t("lineage.results.failureTitle", { to: failure.to, name: failure.name, from: failure.from })}
      withCloseButton
      closeButtonLabel={t("common.link.dismiss")}
      onClose={() => onDismiss(failure)}
      style={{ overflowWrap: "anywhere" }}
    >
      {failure.message}
    </Alert>
  ));
}

/** What a list without a row says, by which list it is and whether it was asked with a filter. */
function NoRows({ state, filtered }: { state: (typeof LINEAGE_CHECK_STATES)[number]; filtered: boolean }) {
  const { t } = useTranslation();
  const said = {
    TO_CHECK: { none: t("lineage.results.empty"), matching: t("lineage.results.noMatches"), hint: t("lineage.results.emptyHint") },
    EXEMPT: {
      none: t("lineage.results.noDecisions"),
      matching: t("lineage.results.noDecisionMatches"),
      hint: t("lineage.results.noDecisionsHint"),
    },
    SILENT: {
      none: t("lineage.results.noSilent"),
      matching: t("lineage.results.noSilentMatches"),
      hint: t("lineage.results.noSilentHint"),
    },
  }[state];
  return <EmptyState icon={IconChecks} label={filtered ? said.matching : said.none} hint={said.hint} />;
}

/** The tick of all the rows on the page. */
type SelectPage = { checked: boolean; indeterminate: boolean; disabled: boolean; onToggle: (on: boolean) => void };

function ChecksTable({
  items,
  selectPage,
  children,
}: {
  items: ReadonlyArray<LineageCheck>;
  /** Null where rows are not settled together: among the decided ones. */
  selectPage: SelectPage | null;
  children: (check: LineageCheck, index: number) => ReactNode;
}) {
  const { t } = useTranslation();
  // By the rows and not by the choice above: the rows of before may still be on screen.
  const decided = items.some((check) => check.exemptionId !== null);
  return (
    <Table.ScrollContainer minWidth={decided ? 1100 : 930}>
      <DataTable label={t("lineage.results.title")}>
        <Table.Thead>
          <Table.Tr>
            {selectPage && (
              <Table.Th style={{ width: 1 }}>
                <Checkbox
                  aria-label={t("assets.select.page")}
                  checked={selectPage.checked}
                  indeterminate={selectPage.indeterminate}
                  disabled={selectPage.disabled}
                  onChange={(event) => selectPage.onToggle(event.currentTarget.checked)}
                />
              </Table.Th>
            )}
            <Table.Th>{t("lineage.results.classification")}</Table.Th>
            <Table.Th>{t("lineage.results.result")}</Table.Th>
            <Table.Th>{t("lineage.results.source")}</Table.Th>
            {decided && <Table.Th>{t("lineage.results.decision")}</Table.Th>}
            <Table.Th>{t("common.table.operations")}</Table.Th>
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>{items.map((check, index) => children(check, index))}</Table.Tbody>
      </DataTable>
    </Table.ScrollContainer>
  );
}

/**
 * The results to check across the catalog, those a person has decided about, and the decisions that say nothing now
 * (`.claude/docs/catalog-model.md` "Results to check"). The server says which; each row is answered here as from the picture of the
 * lineage, by anybody who is signed in.
 * What failed stays said until the same decision goes through or the person has read it, in its row or, when the row is not on
 * screen, above the list. Several rows to check that are on screen can also be ticked and settled in one run (`ResultsBulkBar`).
 */
export default function ResultsToCheck() {
  const { t } = useTranslation();
  const filterState = useViewFilters(SETTINGS_KEY, CHECK_FIELDS);
  const { applied } = filterState;
  const params = filterState.params<LineageCheckParams>();
  const { page, setPage, pageSize, setPageSize } = usePagedSort<"name">("name", [JSON.stringify(params)], {
    key: SETTINGS_KEY,
    sortFields: ["name"],
  });
  const { data, isLoading, isError, error, isPlaceholderData, refetch } = useQuery({
    queryKey: ["graph", "lineageChecks", params, page, pageSize],
    queryFn: ({ signal }) => listLineageChecks({ ...params, page, pageSize }, signal),
    // The rows of before stay while the next ones come, but never those of another list under this one's name.
    placeholderData: (previous, query) => ((query?.queryKey[2] as LineageCheckParams | undefined)?.state === params.state ? previous : undefined),
  });
  useLastPageFallback(data, { page, pageSize, setPage });
  const items = data?.items ?? [];
  // Rows of before stay on screen while the next ones come: they are not this question's answer.
  const fresh = data !== undefined && !isPlaceholderData;
  const selection = useResultsSelection(JSON.stringify([params, page, pageSize]), fresh ? items.map(keyOf) : null);
  const askedWithFilter = useAskedWithFilter(applied.classification !== null || applied.databaseId !== null, isPlaceholderData);

  const rowFailures = useRowFailures();
  const report = (check: LineageCheck, decision: Decided, failed: unknown) =>
    rowFailures.report({
      pairId: pairId(check),
      classificationId: check.classification.id,
      decision,
      from: check.from.path,
      to: check.to.path,
      name: check.classification.name,
      message: decisionRefusal(failed, t, decision),
    });
  const settle = (key: string, only?: Decided) =>
    rowFailures.clear((f) => failureKey(f) === key && (only === undefined || f.decision === only));
  // Rows that are settled, whichever way: what failed at marking or deciding them is moot, and they are not selected any more.
  const settled = (gone: (key: string) => boolean) => {
    rowFailures.clear((f) => f.decision !== "takeBack" && gone(failureKey(f)));
    selection.untick(gone);
  };
  const bulk = useResultsBulk();

  const list = useRef<HTMLDivElement>(null);
  const dialog = useModalTarget<Asked>();
  const [taking, setTaking] = useState<Asked | null>(null);
  const rows = useRowFocus(list);

  const save = useCreateLineageExemption(
    (asked) => {
      const saved = rowKey(`${asked.fromId}:${asked.toId}`, asked.classificationId);
      settle(saved);
      // At once, and not only when the list no longer has it: reading it again may fail, and the row would be marked with the others.
      selection.untick((key) => key === saved);
    },
    (failed) => {
      if (dialog.target) report(dialog.target.check, "exempt", failed);
    },
  );
  const takeBack = useTakeBackLineageExemption(
    () => {
      if (!taking) return;
      settle(keyOf(taking.check));
      rows.focusFrom(taking.was, keyOf(taking.check), [keyOf(taking.check)]);
    },
    (failed) => {
      if (taking) report(taking.check, "takeBack", failed);
    },
  );
  const dialogOpen = dialog.opened || takeBack.opened || bulk.marking.opened || bulk.deciding.opened;
  useFocusAfterRowLeft(rows, dialogOpen);
  const keepFocus = useFocusAfterRemoval(list, dialogOpen);

  // A dialog closed without its answer: what it said has been read there, and a row that left meanwhile took its button along.
  const closed = (asked: Asked | null, failed: boolean, decision: Decided) => {
    if (!asked) return;
    if (failed) settle(keyOf(asked.check), decision);
    if (!asked.opener.isConnected) rows.focusFrom(asked.was, keyOf(asked.check));
  };
  const closeDialog = () => {
    dialog.close();
    closed(dialog.target, save.isError, "exempt");
  };
  const closeTakeBack = () => {
    if (takeBack.mutation.isPending) return;
    takeBack.cancelDelete();
    closed(taking, takeBack.mutation.isError, "takeBack");
  };

  const shown = new Set(items.map(keyOf));
  // The dialog that is open says the failure of its own decision.
  const asking = (dialog.opened && dialog.target) || (takeBack.opened && taking) || null;
  const itsOwn: Decided = dialog.opened ? "exempt" : "takeBack";
  const unsaid = rowFailures.failures.filter((f) => !(asking && failureKey(f) === keyOf(asking.check) && f.decision === itsOwn));
  // In the order they came, so that a row says the latest of its own.
  const inRow = new Map(unsaid.map((f) => [failureKey(f), f]));
  const title = t("lineage.results.title");
  // Taking back a decision that says nothing brings nothing back among the results: it has its own words.
  const clearing = taking !== null && taking.check.silentBecause !== null;
  const takenBack = { to: taking?.check.to.path ?? "", name: taking?.check.classification.name ?? "" };

  const pageRows: PickedResult[] = items.map((check) => ({
    key: keyOf(check),
    fromId: check.from.id,
    toId: check.to.id,
    classificationId: check.classification.id,
    name: check.classification.name,
  }));
  const picked = pageRows.filter((row) => selection.keys.has(row.key));
  // By the rows and not by the choice above, as the column of the decisions is.
  const selectable = items.every((check) => check.exemptionId === null);
  const unpickable = !fresh || bulk.running;
  /** As a run starts: what it gives back is told what the run settled, and finds the rows as they were. */
  const startRun = () => {
    const was = rows.order();
    return (gone: (key: string) => boolean) => {
      settled(gone);
      // With nothing left selected the bar goes, and the button that was pressed with it.
      if (picked.every((row) => gone(row.key))) rows.focusFrom(was, was.find(gone) ?? was[0] ?? "", was.filter(gone));
    };
  };
  const toList = () => {
    const order = rows.order();
    rows.focusFrom(order, order[0] ?? "");
  };

  let body = null;
  // A page past the end has rows elsewhere: it is on its way to them, and says nothing of there being none.
  if ((isLoading && !data) || (items.length === 0 && (data?.total ?? 0) > 0)) body = <LoadingBlock />;
  else if (items.length > 0) {
    body = (
      <ChecksTable
        items={items}
        selectPage={
          selectable
            ? {
                checked: picked.length === pageRows.length,
                indeterminate: picked.length > 0 && picked.length < pageRows.length,
                disabled: unpickable,
                onToggle: (on) => selection.tick(pageRows.map((row) => row.key), on),
              }
            : null
        }
      >
        {(check, index) => {
          const key = keyOf(check);
          const failed = inRow.get(key);
          return (
            <ResultCheckRow
              key={key}
              rowKey={key}
              check={check}
              selection={
                selectable
                  ? { selected: selection.keys.has(key), disabled: unpickable, onToggle: (on) => selection.tick([key], on) }
                  : null
              }
              running={bulk.running}
              saving={save.isPending && dialog.target !== null && keyOf(dialog.target.check) === key}
              failure={failed ?? null}
              onDismiss={() => {
                rows.focusFrom(rows.order(), key);
                settle(key, failed?.decision);
              }}
              onMarked={() => settled(rowsOfMarked([pageRows[index]]))}
              onMarkFailed={(failed) => report(check, "mark", failed)}
              onLacks={(opener) => {
                save.reset();
                dialog.open({ check, was: rows.order(), opener });
              }}
              onTakeBack={(opener) => {
                if (check.exemptionId === null) return;
                setTaking({ check, was: rows.order(), opener });
                takeBack.requestDelete({
                  id: check.exemptionId,
                  classificationId: check.classification.id,
                  silent: check.silentBecause !== null,
                });
              }}
            />
          );
        }}
      </ChecksTable>
    );
  } else if (!isError) body = <NoRows state={applied.state} filtered={askedWithFilter} />;

  return (
    <Stack gap="md">
      <PageHeader title={title} description={t("lineage.results.description")} />
      <CheckFilters state={filterState} />
      <FailuresElsewhere
        failures={unsaid.filter((f) => !shown.has(failureKey(f)))}
        onDismiss={(failure) => {
          list.current?.focus();
          settle(failureKey(failure), failure.decision);
        }}
      />
      {isError && (
        <LoadFailure
          error={error}
          narrowed={applied}
          onRetry={() => {
            keepFocus();
            void refetch();
          }}
        />
      )}
      <ResultsBulkBar
        picked={picked}
        bulk={bulk}
        onClear={selection.clear}
        keepFocus={keepFocus}
        toList={toList}
        onRun={startRun}
      />
      <Box ref={list} tabIndex={-1} role="group" aria-label={title} aria-busy={isPlaceholderData || undefined} onFocus={rows.onFocus}>
        {body}
      </Box>
      <PaginationBar total={data?.total ?? 0} page={page} pageSize={pageSize} onPageChange={setPage} onPageSizeChange={setPageSize} />

      <LineageExemptionModal
        opened={dialog.opened}
        classification={dialog.target?.check.classification ?? null}
        fromId={dialog.target?.check.from.id ?? 0}
        toId={dialog.target?.check.to.id ?? 0}
        from={dialog.target?.check.from.path ?? ""}
        to={dialog.target?.check.to.path ?? ""}
        save={save}
        errorMessage={(failed) => decisionRefusal(failed, t, "exempt")}
        onClose={closeDialog}
        onDone={() => {
          dialog.close();
          if (dialog.target) rows.focusFrom(dialog.target.was, keyOf(dialog.target.check), [keyOf(dialog.target.check)]);
        }}
      />
      <ConfirmActionModal
        opened={takeBack.opened}
        onClose={closeTakeBack}
        title={t(clearing ? "lineage.checks.clearTitle" : "lineage.checks.takeBackTitle")}
        message={t(clearing ? "lineage.checks.clearBody" : "lineage.checks.takeBackBody", takenBack)}
        cancelLabel={t("common.action.cancel")}
        confirmLabel={t(clearing ? "lineage.checks.clear" : "lineage.checks.takeBack")}
        onConfirm={takeBack.confirmDelete}
        loading={takeBack.mutation.isPending}
        // A decision that is gone cannot be taken back a second time either.
        confirmDisabled={takeBack.mutation.error instanceof ApiError && takeBack.mutation.error.status === 404}
        error={
          takeBack.mutation.isError
            ? {
                title: t(clearing ? "lineage.checks.clearFailed" : "lineage.checks.takeBackFailed"),
                message: decisionRefusal(takeBack.mutation.error, t, "takeBack"),
              }
            : null
        }
      />
    </Stack>
  );
}
