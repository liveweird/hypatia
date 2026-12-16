import { useRef, useState } from "react";
import { Alert, Anchor, Badge, Group, Paper, Stack, Text, Title } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { Asset } from "../api/assets";
import type { Suggestion } from "../api/suggestions";
import { ASSET_SUGGESTION_LIMIT, useAssetSuggestions } from "../hooks/useAssetSuggestions";
import { useReturnFocus } from "../hooks/useReturnFocus";
import { useSuggestionDecisions } from "../hooks/useSuggestionDecisions";
import { showSuggestionsOf } from "../hooks/useSuggestionFilters";
import { saveErrorMessage } from "../utils/saveError";
import HintedBadge from "./HintedBadge";
import LabelledText from "./LabelledText";
import MarkedName from "./MarkedName";
import SuggestionChange from "./SuggestionChange";
import SuggestionDecisionModal, { type DecisionModal } from "./SuggestionDecisionModal";
import SuggestionDecisionReport from "./SuggestionDecisionReport";
import SuggestionRowActions from "./SuggestionRowActions";
import SuggestionStatusCell from "./SuggestionStatusCell";
import type { SuggestionRowCommand } from "./SuggestionsTable";
import TimeAgo from "./TimeAgo";

/** One waiting suggestion of the page's asset: what, what is there now, from which key and since when, its condition, and its decisions. */
function Item({
  row,
  asset,
  busy,
  onCommand,
}: {
  row: Suggestion;
  asset: Asset;
  busy: boolean;
  onCommand: (command: SuggestionRowCommand, row: Suggestion) => void;
}) {
  const { t } = useTranslation();
  return (
    <Group align="flex-start" justify="space-between" gap="md" wrap="wrap" py="sm">
      <Stack gap={4} style={{ flex: "1 1 320px", minWidth: 0 }}>
        <SuggestionChange suggestion={row} viewpoint={asset.id} />
        <SuggestionRowActions suggestion={row} busy={busy} onCommand={(command) => onCommand(command, row)} />
      </Stack>
      <Stack gap={4} align="flex-start" style={{ flex: "1 1 220px", minWidth: 0, maxWidth: 320 }}>
        <Group gap={6}>
          <LabelledText label={t("suggestions.column.key")}>
            <Text size="sm" fw={500} style={{ overflowWrap: "break-word" }}>
              <MarkedName text={row.client.name} />
            </Text>
          </LabelledText>
          {row.client.revoked && <HintedBadge color="gray" label={t("suggestions.revoked.label")} hint={t("suggestions.revoked.hint")} />}
        </Group>
        <LabelledText label={t("suggestions.column.firstSuggested")}>
          <TimeAgo at={row.createdAt} size="xs" />
        </LabelledText>
        <SuggestionStatusCell suggestion={row} />
      </Stack>
    </Group>
  );
}

/**
 * What agents suggested about this asset, for a person to decide on where they are looking at it: shown only while something waits
 * (and while what a decision did is still being told). It is its own card and never a part of the metadata: nothing that is
 * suggested is shown as if it were known. The decisions are the suggestions page's (`useSuggestionDecisions`, its dialogs and its
 * report); after one the asset, its links, its history and the counts are refreshed.
 */
export default function AssetSuggestionsCard({ asset }: { asset: Asset }) {
  const { t, i18n } = useTranslation();
  const query = useAssetSuggestions(asset);
  const decisions = useSuggestionDecisions(() => undefined);
  const [modal, setModal] = useState<DecisionModal | null>(null);
  const returnFocus = useReturnFocus();
  const root = useRef<HTMLDivElement>(null);
  const heading = useRef<HTMLHeadingElement>(null);

  const rows = query.data?.items ?? [];
  const total = query.data?.total ?? rows.length;
  const failed = decisions.error !== null && modal?.kind !== "reject";
  if (rows.length === 0 && !decisions.report && !failed && !modal) return null;

  // What had the focus may be gone with its row: the report of this very decision has it, else the card, else the page.
  const somewhere = (withReport: boolean) =>
    (withReport ? root.current?.querySelector<HTMLElement>("[data-report]") : null) ??
    heading.current ??
    document.getElementById("main-content");
  const close = (decided: boolean) => {
    setModal(null);
    decisions.clearError();
    returnFocus.restore(() => somewhere(decided));
  };
  const open = (next: DecisionModal) => {
    returnFocus.remember();
    decisions.clearError();
    setModal(next);
  };
  const onCommand = (command: SuggestionRowCommand, row: Suggestion) => {
    if (decisions.busy) return;
    decisions.clearError();
    if (command === "approve") void decisions.decide("approve", [row]);
    else if (command === "reject") open({ kind: "reject", rows: [row] });
    else if (command === "force" || command === "edit") open({ kind: "approve", row, mode: command });
  };
  const dismiss = () => {
    decisions.dismissReport();
    requestAnimationFrame(() => somewhere(false)?.focus());
  };
  const format = (count: number) => count.toLocaleString(i18n.language);

  return (
    <Paper withBorder radius="md" p="md" ref={root}>
      <Stack gap="xs">
        <Group gap="sm" align="center">
          <Title order={3} size="h4" tabIndex={-1} ref={heading} style={{ outline: "none" }}>
            {t("suggestions.title")}
          </Title>
          {rows.length > 0 && (
            <Badge color="orange" variant="light" tt="none">
              {t("suggestions.card.count", { count: total, formatted: format(total) })}
            </Badge>
          )}
        </Group>
        {rows.length > 0 && (
          <Text size="sm" c="dimmed">
            {t("suggestions.card.hint")}
          </Text>
        )}

        {/* In the page before anything is said in it, or what appears with its text is easily missed. */}
        <div role="status" aria-live="polite">
          {decisions.report && <SuggestionDecisionReport report={decisions.report} focus onDismiss={dismiss} />}
        </div>
        {failed && (
          <Alert color="red" variant="light" title={t("suggestions.decide.failedTitle")} withCloseButton closeButtonLabel={t("suggestions.report.dismiss")} onClose={decisions.clearError}>
            {saveErrorMessage(decisions.error, t, { failedStatus: "common.error.saveFailedStatus", failed: "common.error.saveFailedNetwork" })}{" "}
            {t("suggestions.card.tryAgain")}
          </Alert>
        )}

        <Stack gap={0} role="list" aria-label={t("suggestions.card.list")}>
          {rows.map((row, index) => (
            <div key={row.id} role="listitem" style={index > 0 ? { borderTop: "1px solid var(--mantine-color-default-border)" } : undefined}>
              <Item row={row} asset={asset} busy={decisions.busy} onCommand={onCommand} />
            </div>
          ))}
        </Stack>

        {total > ASSET_SUGGESTION_LIMIT && (
          <Group gap="xs">
            <Text size="sm" c="dimmed">
              {t("suggestions.card.shown", { shown: format(rows.length), total: format(total) })}
            </Text>
            <Anchor component={RouterLink} to="/suggestions" size="sm" fw={600} onClick={() => showSuggestionsOf(asset)}>
              {t("suggestions.card.reviewAll")}
            </Anchor>
          </Group>
        )}
      </Stack>
      {modal && <SuggestionDecisionModal modal={modal} decisions={decisions} onClose={close} />}
    </Paper>
  );
}
