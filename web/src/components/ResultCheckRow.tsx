import { useRef } from "react";
import { Alert, Anchor, Badge, Button, Checkbox, Group, Stack, Table, Text } from "@mantine/core";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { LineageCheck } from "../api/lineageChecks";
import { useFocusAfterFailure } from "../hooks/useFocusAfterRemoval";
import { useResultMark } from "../hooks/useResultMark";
import { WRAPPING_BUTTON } from "../utils/layout";
import { checkPictureLink } from "../utils/viewLinks";
import MarkedName from "./MarkedName";
import TimeAgo from "./TimeAgo";

const WRAP = { overflowWrap: "anywhere" } as const;

/** Why a decision says nothing now, as the server answers it. */
const SILENCE: Record<NonNullable<LineageCheck["silentBecause"]>, ParseKeys> = {
  COLUMN_REMOVED: "lineage.results.silence.COLUMN_REMOVED",
  NO_FLOW: "lineage.results.silence.NO_FLOW",
  RESULT_MARKED: "lineage.results.silence.RESULT_MARKED",
  SOURCE_UNMARKED: "lineage.results.silence.SOURCE_UNMARKED",
};

/** Why it says nothing now, if so; why somebody decided it, in plain text and never Markdown, who and when. */
function Decision({ check }: { check: LineageCheck }) {
  const { t } = useTranslation();
  return (
    <Stack gap={4}>
      {check.silentBecause !== null && (
        <Text size="sm" c="dimmed">
          {t(SILENCE[check.silentBecause])}
        </Text>
      )}
      {check.note ? (
        <Text size="sm" style={{ whiteSpace: "pre-wrap", ...WRAP }}>
          {t("lineage.checks.reason")}: {check.note}
        </Text>
      ) : (
        <Text size="sm" c="dimmed">
          {t("lineage.checks.noReason")}
        </Text>
      )}
      {check.exemptedAt !== null && (
        <Text size="xs" style={WRAP}>
          {t("lineage.checks.decidedBy")}: {check.exemptedByName}
          {check.exemptedByName ? ", " : ""}
          <TimeAgo at={check.exemptedAt} size="xs" />
        </Text>
      )}
    </Stack>
  );
}

/** One column of the pair, on the way to its page. */
function EndCell({ end }: { end: LineageCheck["from"] }) {
  return (
    <Table.Td style={WRAP}>
      <Anchor component={RouterLink} to={`/assets/${end.id}`} size="sm">
        <MarkedName text={end.path} />
      </Anchor>
    </Table.Td>
  );
}

/**
 * One row of the list: a pair of columns and a classification. A result to check is marked with one press or, through the dialog
 * the page opens, said not to need it; neither can be given while the other, or a run over several rows, is under way. It can also
 * be ticked for such a run. A decided one says why and by whom and can be taken back; one that says nothing now says why that is,
 * and is cleared instead. `data-row` is how the page finds the row to give the keyboard to.
 */
export default function ResultCheckRow({
  check,
  rowKey,
  omit,
  selection,
  running,
  saving,
  failure,
  onDismiss,
  onMarked,
  onMarkFailed,
  onLacks,
  onTakeBack,
}: {
  check: LineageCheck;
  rowKey: string;
  /** The end that every row shares, which the page already says: the card of a column, as a source or as the result. */
  omit?: "from" | "to";
  /** The row's tick, where rows can be settled together. `disabled`: the rows on screen are not to be ticked now. */
  selection: { selected: boolean; disabled: boolean; onToggle: (on: boolean) => void } | null;
  /** Several rows are being settled. */
  running: boolean;
  /** That the result does not need it is being saved. */
  saving: boolean;
  /** What went wrong with the last decision of this row. */
  failure: { message: string; attempt: number } | null;
  onDismiss: () => void;
  onMarked: () => void;
  onMarkFailed: (error: unknown) => void;
  onLacks: (opener: HTMLElement) => void;
  onTakeBack: (opener: HTMLElement) => void;
}) {
  const { t } = useTranslation();
  const mark = useResultMark(onMarked, onMarkFailed);
  const button = useRef<HTMLButtonElement>(null);
  // The button was disabled while it waited, which may have taken the keyboard from it.
  useFocusAfterFailure(mark.isError || mark.isSuccess, () => button.current);
  const { classification, from, to } = check;
  const named = { to: to.path, from: from.path, name: classification.name };
  const silent = check.silentBecause !== null;
  return (
    <Table.Tr data-row={rowKey} bg={selection?.selected ? "var(--mantine-color-default-hover)" : undefined}>
      {selection && (
        <Table.Td>
          <Checkbox
            aria-label={t("lineage.checks.bulk.selectRow", named)}
            checked={selection.selected}
            disabled={selection.disabled}
            onChange={(event) => selection.onToggle(event.currentTarget.checked)}
          />
        </Table.Td>
      )}
      <Table.Td style={WRAP}>
        <Badge color={classification.color} size="sm" tt="none">
          {classification.name}
        </Badge>
      </Table.Td>
      {omit !== "to" && <EndCell end={to} />}
      {omit !== "from" && <EndCell end={from} />}
      {check.exemptionId !== null && (
        <Table.Td>
          <Decision check={check} />
        </Table.Td>
      )}
      <Table.Td>
        <Stack gap={6} align="flex-start">
          <Group gap={6}>
            {check.exemptionId === null ? (
              <>
                <Button
                  ref={button}
                  size="compact-xs"
                  loading={mark.isPending}
                  disabled={saving || running}
                  styles={WRAPPING_BUTTON}
                  aria-label={t("lineage.results.markAria", named)}
                  onClick={() => mark.mutate({ resultId: to.id, classificationId: classification.id })}
                >
                  {t("lineage.results.mark")}
                </Button>
                <Button
                  size="compact-xs"
                  variant="default"
                  disabled={mark.isPending || running}
                  styles={WRAPPING_BUTTON}
                  aria-label={t("lineage.results.lacksAria", named)}
                  onClick={(event) => onLacks(event.currentTarget)}
                >
                  {t("lineage.results.lacks")}
                </Button>
              </>
            ) : (
              <Button
                size="compact-xs"
                variant="default"
                styles={WRAPPING_BUTTON}
                aria-label={t(silent ? "lineage.results.clearAria" : "lineage.results.takeBackAria", named)}
                onClick={(event) => onTakeBack(event.currentTarget)}
              >
                {t(silent ? "lineage.checks.clear" : "lineage.checks.takeBack")}
              </Button>
            )}
          </Group>
          {/* The picture draws nothing of a decision that says nothing. */}
          {to.tableId !== null && !silent && (
            <Anchor
              component={RouterLink}
              to={checkPictureLink(to.tableId, classification.key)}
              size="xs"
              aria-label={t("lineage.results.pictureAria", named)}
            >
              {t("lineage.paths.showInPicture")}
            </Anchor>
          )}
          {failure && (
            <Alert
              key={failure.attempt}
              color="red"
              variant="light"
              p="xs"
              withCloseButton
              closeButtonLabel={t("common.link.dismiss")}
              onClose={onDismiss}
            >
              {failure.message}
            </Alert>
          )}
        </Stack>
      </Table.Td>
    </Table.Tr>
  );
}
