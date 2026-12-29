import { Alert, Button, Group, Paper, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { DECISION_LIMIT, decidingText, type Suggestion } from "../api/suggestions";
import { isReady, ownerRisks } from "../utils/suggestionRules";
import { isCut } from "../utils/visibleText";
import SuggestionOwnerChanges from "./SuggestionOwnerChanges";

/**
 * The bar over the list while rows are selected: how many (and how many are on other pages), what would be skipped, what was not read
 * in full, what can change an owner, and the decisions. It informs and never blocks, except that nothing is approved when nothing is
 * ready. The selection is the caller's. The summary and the decisions stay in view under the header while the page scrolls; the
 * warning about owners and the notes are beneath it.
 */
export default function SuggestionBulkBar({
  rows,
  pageIds,
  wasOpened,
  full,
  busy,
  onApprove,
  onReject,
  onClear,
  onUnselect,
  onOpen,
}: {
  rows: ReadonlyArray<Suggestion>;
  /** The ids of the rows on the page that is shown; null while that page is still on its way (an old one is no basis for "elsewhere"). */
  pageIds: ReadonlySet<number> | null;
  /** Whether a row's cut text was ever opened. */
  wasOpened: (row: Suggestion) => boolean;
  /** 500 are selected: no more can be added, and a tick that did not fit said so. */
  full: boolean;
  busy: boolean;
  onApprove: () => void;
  onReject: () => void;
  onClear: () => void;
  /** Takes these rows out of the selection. */
  onUnselect: (rows: ReadonlyArray<Suggestion>) => void;
  /** Opens the cut texts of these rows, which are on the page. */
  onOpen: (rows: ReadonlyArray<Suggestion>) => void;
}) {
  const { t, i18n } = useTranslation();
  const format = (count: number) => count.toLocaleString(i18n.language);
  const onPage = (row: Suggestion) => !pageIds || pageIds.has(row.id);
  const elsewhere = rows.filter((row) => !onPage(row)).length;
  const ready = rows.filter(isReady);
  const skipped = rows.filter((row) => !isReady(row));
  const unread = rows.filter((row) => {
    const text = decidingText(row);
    return text !== null && isCut(text) && !wasOpened(row);
  });
  // Only a row that is on the screen can be opened: the others are read by going to their page.
  const unreadHere = unread.filter(onPage);
  const unreadElsewhere = unread.length - unreadHere.length;
  const owners = ownerRisks(ready);
  const notes = skipped.length > 0 || unread.length > 0 || full;
  return (
    <>
      {/* Sticky under the header: a page of 20 rows is longer than the screen, and the buttons must be where the ticking is. */}
      <Paper
        withBorder
        shadow="sm"
        radius="md"
        p="sm"
        role="region"
        aria-label={t("suggestions.bulk.region")}
        aria-busy={busy}
        style={{ position: "sticky", top: "calc(var(--app-shell-header-offset, 0px) + 4px)", zIndex: 20 }}
      >
        <Group justify="space-between" gap="sm">
          <Text size="sm" fw={500} aria-live="polite">
            {t("suggestions.bulk.selected", { count: rows.length, formatted: format(rows.length) })}
            {elsewhere > 0 && `. ${t("suggestions.bulk.elsewhere", { count: elsewhere, formatted: format(elsewhere) })}`}
          </Text>
          <Group gap="xs">
            <Button size="xs" color="teal" onClick={onApprove} disabled={busy || ready.length === 0}>
              {t("suggestions.bulk.approve", { count: ready.length, formatted: format(ready.length) })}
            </Button>
            <Button size="xs" variant="default" onClick={onReject} disabled={busy}>
              {t("suggestions.bulk.reject", { count: rows.length, formatted: format(rows.length) })}
            </Button>
            <Button size="xs" variant="subtle" color="gray" onClick={onClear} disabled={busy}>
              {t("suggestions.bulk.clear")}
            </Button>
          </Group>
        </Group>
      </Paper>
      {/* Not among the notes below: it leaves nothing out, it says what the decision would do. */}
      <SuggestionOwnerChanges changing={owners.changing} together={owners.together} />
      {notes && (
        // What the decision would leave out or has not read: beneath the bar, and not in it, which would cover a third of a phone.
        <Stack gap="xs" role="group" aria-label={t("suggestions.bulk.notes")}>
          {skipped.length > 0 && (
            <Alert color="orange" variant="light" py={6}>
              <Group justify="space-between" gap="sm">
                <Text size="sm">
                  {t("suggestions.bulk.skip", { count: skipped.length, formatted: format(skipped.length) })}
                  {ready.length === 0 && ` ${t("suggestions.bulk.skipAll")}`}
                </Text>
                <Button size="compact-xs" variant="default" onClick={() => onUnselect(skipped)} disabled={busy}>
                  {t("suggestions.bulk.unselectSkipped", { count: skipped.length })}
                </Button>
              </Group>
            </Alert>
          )}
          {unread.length > 0 && (
            <Alert color="orange" variant="light" py={6}>
              <Group justify="space-between" gap="sm">
                <Text size="sm">
                  {t("suggestions.bulk.unread", { count: unread.length, formatted: format(unread.length) })}
                  {unreadElsewhere > 0 &&
                    ` ${t("suggestions.bulk.unreadElsewhere", { count: unreadElsewhere, formatted: format(unreadElsewhere) })}`}
                </Text>
                {unreadHere.length > 0 && (
                  <Button size="compact-xs" variant="default" onClick={() => onOpen(unreadHere)} disabled={busy}>
                    {t("suggestions.bulk.openUnread", { count: unreadHere.length })}
                  </Button>
                )}
              </Group>
            </Alert>
          )}
          {full && (
            <Alert color="orange" variant="light" py={6}>
              {t("suggestions.bulk.limit", { limit: DECISION_LIMIT })}
            </Alert>
          )}
        </Stack>
      )}
    </>
  );
}
