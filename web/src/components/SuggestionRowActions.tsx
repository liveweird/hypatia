import { Button, Group, Menu, ActionIcon } from "@mantine/core";
import { IconDotsVertical, IconPencil } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { Suggestion } from "../api/suggestions";
import { canEdit, canForce, changeLabelKey, isReady, qualifiedName } from "../utils/suggestionRules";
import type { RowCommand } from "../hooks/useSuggestionRowKeys";

/**
 * The decisions on one waiting suggestion, in its first cell so that they are in reach on a phone without moving the table:
 * "Approve" when it is ready, "Approve anyway…" (which first shows what is there now) when a person may approve it over what
 * stands in the way, and "Reject" always; "Edit and approve" is in the menu. Nothing here is in bulk.
 */
export default function SuggestionRowActions({
  suggestion,
  busy,
  onCommand,
}: {
  suggestion: Suggestion;
  busy: boolean;
  onCommand: (command: RowCommand | "force") => void;
}) {
  const { t } = useTranslation();
  const what = `${t(changeLabelKey(suggestion))}, ${qualifiedName(suggestion)}`;
  const ready = isReady(suggestion);
  const edit = canEdit(suggestion) && (ready || canForce(suggestion));
  return (
    <Group gap={4} mt={6} wrap="wrap">
      {ready && (
        <Button size="compact-xs" color="teal" variant="light" disabled={busy} aria-label={t("suggestions.row.approve", { what })} onClick={() => onCommand("approve")}>
          {t("suggestions.row.approveShort")}
        </Button>
      )}
      {canForce(suggestion) && (
        <Button size="compact-xs" color="orange" variant="light" disabled={busy} aria-label={t("suggestions.row.force", { what })} onClick={() => onCommand("force")}>
          {t("suggestions.row.forceShort")}
        </Button>
      )}
      <Button size="compact-xs" color="red" variant="light" disabled={busy} aria-label={t("suggestions.row.reject", { what })} onClick={() => onCommand("reject")}>
        {t("suggestions.row.rejectShort")}
      </Button>
      {edit && (
        <Menu>
          <Menu.Target>
            <ActionIcon size="sm" variant="subtle" color="gray" disabled={busy} aria-label={t("suggestions.row.more", { what })}>
              <IconDotsVertical size={14} />
            </ActionIcon>
          </Menu.Target>
          <Menu.Dropdown>
            <Menu.Item leftSection={<IconPencil size={14} />} onClick={() => onCommand("edit")}>
              {t("suggestions.row.edit")}
            </Menu.Item>
          </Menu.Dropdown>
        </Menu>
      )}
    </Group>
  );
}
