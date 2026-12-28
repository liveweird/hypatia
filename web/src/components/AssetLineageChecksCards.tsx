import { useLayoutEffect, useRef, useState } from "react";
import { Alert, Paper, Stack, Table, Text, Title } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import type { Asset } from "../api/assets";
import { listAssetLineageChecks, type LineageCheck, type LineageCheckRole } from "../api/lineageChecks";
import { useRowFailures } from "../hooks/useDecisionFailure";
import { focusIsLost } from "../hooks/useFocusAfterRemoval";
import { useCreateLineageExemption, useTakeBackLineageExemption } from "../hooks/useLineageExemptions";
import { useModalTarget } from "../hooks/useModalTarget";
import { rowsOfMarked } from "../hooks/useResultsBulk";
import { decisionRefusal, type Decided } from "../utils/decisionRefusal";
import { ASSET_LINEAGE_CHECKS_MAX } from "../utils/limits";
import { failureKey, failureOfRow, keyOf, rowKey, unsaidFailures } from "../utils/resultChecks";
import { loadErrorMessage } from "../utils/saveError";
import DataTable from "./DataTable";
import FailuresElsewhere from "./FailuresElsewhere";
import LineageExemptionModal from "./LineageExemptionModal";
import ResultCheckRow from "./ResultCheckRow";
import TakeBackDecisionModal from "./TakeBackDecisionModal";

/** The row a dialog was opened for, as it was then, and the button that was pressed. */
type Asked = { check: LineageCheck; opener: HTMLElement };

/** The three kinds of row, each said by the heading of its table. */
const SECTIONS = ["toCheck", "decided", "silent"] as const;
type Section = (typeof SECTIONS)[number];
const HEADINGS: Record<Section, ParseKeys> = {
  toCheck: "lineage.results.toCheck",
  decided: "lineage.results.decided",
  silent: "lineage.results.silent",
};

function sectionOf(check: LineageCheck): Section {
  if (check.exemptionId === null) return "toCheck";
  return check.silentBecause === null ? "decided" : "silent";
}

/**
 * How the card reads for each end of the flows that the page's column can be. `omit` is that end, which no row says again, and
 * `other` heads the column of the other one. As a source, a table's name says the direction too: it is told by that from the
 * tables of the other card.
 */
const VIEWS = {
  RESULT: {
    title: "assets.checks.title",
    titleDecided: "assets.checks.titleDecided",
    hint: "assets.checks.hint",
    truncated: "assets.checks.truncated",
    omit: "to",
    other: "lineage.results.source",
    table: null,
  },
  SOURCE: {
    title: "assets.checks.source.title",
    titleDecided: "assets.checks.source.titleDecided",
    hint: "assets.checks.source.hint",
    truncated: "assets.checks.source.truncated",
    omit: "from",
    other: "lineage.results.result",
    table: "assets.checks.source.table",
  },
} as const;

/** Both cards of a column's page: what it is to check for as a result, then the results made from it. */
export default function AssetLineageChecksCards({ column }: { column: Asset }) {
  // The card a person last pressed or focused something in, its dialogs included; none before that.
  const lastUsed = useRef<LineageCheckRole | null>(null);
  const card = (role: LineageCheckRole) => (
    <RoleCard
      column={column}
      columnRole={role}
      onUse={() => {
        lastUsed.current = role;
      }}
      otherWasUsed={() => lastUsed.current !== null && lastUsed.current !== role}
    />
  );
  return (
    <>
      {card("RESULT")}
      {card("SOURCE")}
    </>
  );
}

type RoleCardProps = { column: Asset; columnRole: LineageCheckRole; onUse: () => void; otherWasUsed: () => boolean };

/**
 * What is to check on a column's page, and what was decided about it (`.claude/docs/catalog-model.md` "Results to check"): for
 * the column as a result, or for the results made from it as a source. The rows are those of the list across the catalog,
 * answered as there. It appears only when there is something to say, a failure to read it included. The keyboard never stays
 * nowhere: what leaves gives it to the card, or to the page once the card has left.
 */
function RoleCard({ column, columnRole, onUse, otherWasUsed }: RoleCardProps) {
  const { t } = useTranslation();
  const view = VIEWS[columnRole];
  const { data, isError, error } = useQuery({
    queryKey: ["assets", "lineageChecks", column.id, columnRole],
    queryFn: () => listAssetLineageChecks(column.id, columnRole),
  });
  const items = data?.items ?? [];

  const rowFailures = useRowFailures();
  const report = (check: LineageCheck, decision: Decided, failed: unknown) =>
    rowFailures.report(failureOfRow(check, decision, decisionRefusal(failed, t, decision)));
  const settle = (key: string, only?: Decided) =>
    rowFailures.clear((f) => failureKey(f) === key && (only === undefined || f.decision === only));

  const card = useRef<HTMLDivElement>(null);
  const takeKeyboard = () => (card.current ?? document.getElementById("main-content"))?.focus();
  const dialog = useModalTarget<Asked>();
  const [taking, setTaking] = useState<Asked | null>(null);

  const save = useCreateLineageExemption(
    (asked) => settle(rowKey(`${asked.fromId}:${asked.toId}`, asked.classificationId)),
    (failed) => {
      if (dialog.target) report(dialog.target.check, "exempt", failed);
    },
  );
  const takeBack = useTakeBackLineageExemption(
    () => {
      if (!taking) return;
      settle(keyOf(taking.check));
      takeKeyboard();
    },
    (failed) => {
      if (taking) report(taking.check, "takeBack", failed);
    },
  );
  const dialogOpen = dialog.opened || takeBack.opened;

  // A dialog closed without its answer: what it said has been read there, and a row that left meanwhile took its button along.
  const closed = (asked: Asked | null, failed: boolean, decision: Decided) => {
    if (!asked) return;
    if (failed) settle(keyOf(asked.check), decision);
    if (!asked.opener.isConnected) takeKeyboard();
  };

  // The dialog that is open says the failure of its own decision.
  const asking = (dialog.opened && dialog.target) || (takeBack.opened && taking) || null;
  const unsaid = unsaidFailures(rowFailures.failures, asking ? asking.check : null, dialog.opened ? "exempt" : "takeBack");
  const shown = new Set(items.map(keyOf));
  const elsewhere = unsaid.filter((f) => !shown.has(failureKey(f)));
  // In the order they came, so that a row says the latest of its own.
  const inRow = new Map(unsaid.map((f) => [failureKey(f), f]));

  // What was on screen, to tell when some of it leaves: a row, also for another table of the card, or a failure said above.
  const onScreen = useRef<ReadonlyArray<string>>([]);
  useLayoutEffect(() => {
    if (dialogOpen) return;
    const now = [...items.map((c) => `${keyOf(c)}:${sectionOf(c)}`), ...elsewhere.map((f) => String(f.attempt))];
    const left = onScreen.current.some((key) => !now.includes(key));
    onScreen.current = now;
    // What is done on one card can move a row of the other: a keyboard lost there is for that card to take, whoever is read first.
    if (left && focusIsLost() && !otherWasUsed()) takeKeyboard();
  });

  // Nothing to say: no rows, no failure of a decision, and no failure to read them, which is not the same as none. The card stays
  // behind an open dialog: it would take with it what the dialog has to say.
  if (!isError && !dialogOpen && items.length === 0 && elsewhere.length === 0) return null;

  // Only rows can say that there are decisions: a list that could not be read says nothing about them.
  const decidedOnly = items.length > 0 && items.every((c) => c.exemptionId !== null);
  const title = t(decidedOnly ? view.titleDecided : view.title);

  const row = (check: LineageCheck) => {
    const key = keyOf(check);
    const failed = inRow.get(key);
    return (
      <ResultCheckRow
        key={key}
        rowKey={key}
        check={check}
        omit={view.omit}
        selection={null}
        running={false}
        saving={save.isPending && dialog.target !== null && keyOf(dialog.target.check) === key}
        failure={failed ?? null}
        onDismiss={() => {
          takeKeyboard();
          settle(key, failed?.decision);
        }}
        onMarked={() => {
          const marked = rowsOfMarked([{ toId: check.to.id, classificationId: check.classification.id }]);
          rowFailures.clear((f) => f.decision !== "takeBack" && marked(failureKey(f)));
        }}
        onMarkFailed={(failed) => report(check, "mark", failed)}
        onLacks={(opener) => {
          save.reset();
          dialog.open({ check, opener });
        }}
        onTakeBack={(opener) => {
          if (check.exemptionId === null) return;
          setTaking({ check, opener });
          takeBack.requestDelete({
            id: check.exemptionId,
            classificationId: check.classification.id,
            silent: check.silentBecause !== null,
          });
        }}
      />
    );
  };

  return (
    <Paper ref={card} tabIndex={-1} role="group" aria-label={title} withBorder radius="md" p="md" onFocusCapture={onUse} onPointerDownCapture={onUse}>
      <Stack gap="sm">
        <Stack gap={2}>
          <Title order={3} size="h4">
            {title}
          </Title>
          <Text size="sm" c="dimmed">
            {t(view.hint)}
          </Text>
        </Stack>
        {isError && (
          <Alert color="red" variant="light" title={t("assets.loadFailed")}>
            {loadErrorMessage(error, t)}
          </Alert>
        )}
        <FailuresElsewhere
          failures={elsewhere}
          onDismiss={(failure) => {
            takeKeyboard();
            settle(failureKey(failure), failure.decision);
          }}
        />
        {SECTIONS.map((section) => {
          const rows = items.filter((c) => sectionOf(c) === section);
          if (rows.length === 0) return null;
          const heading = t(HEADINGS[section]);
          return (
            <Stack key={section} gap={4}>
              <Title order={4} size="h5">
                {heading}
              </Title>
              <Table.ScrollContainer minWidth={section === "toCheck" ? 560 : 760}>
                <DataTable label={view.table ? t(view.table, { section: heading }) : heading}>
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th>{t("lineage.results.classification")}</Table.Th>
                      <Table.Th>{t(view.other)}</Table.Th>
                      {section !== "toCheck" && <Table.Th>{t("lineage.results.decision")}</Table.Th>}
                      <Table.Th>{t("common.table.operations")}</Table.Th>
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>{rows.map(row)}</Table.Tbody>
                </DataTable>
              </Table.ScrollContainer>
            </Stack>
          );
        })}
        {data?.truncated && (
          <Text size="sm" c="dimmed">
            {t(view.truncated, { max: ASSET_LINEAGE_CHECKS_MAX })}
          </Text>
        )}
      </Stack>

      <LineageExemptionModal
        opened={dialog.opened}
        classification={dialog.target?.check.classification ?? null}
        fromId={dialog.target?.check.from.id ?? 0}
        toId={dialog.target?.check.to.id ?? 0}
        from={dialog.target?.check.from.path ?? ""}
        to={dialog.target?.check.to.path ?? ""}
        save={save}
        errorMessage={(failed) => decisionRefusal(failed, t, "exempt")}
        onClose={() => {
          dialog.close();
          closed(dialog.target, save.isError, "exempt");
        }}
        onDone={() => {
          dialog.close();
          takeKeyboard();
        }}
      />
      <TakeBackDecisionModal
        takeBack={takeBack}
        check={taking?.check ?? null}
        onClose={() => {
          if (takeBack.mutation.isPending) return;
          takeBack.cancelDelete();
          closed(taking, takeBack.mutation.isError, "takeBack");
        }}
      />
    </Paper>
  );
}
