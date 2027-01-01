import { type ReactNode } from "react";
import { Group, Paper } from "@mantine/core";
import { IconFilter } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { FilterView } from "../api/savedFilters";
import { isBoolean, useStoredState } from "../hooks/useStoredState";
import type { ViewLink } from "../hooks/useViewFilters";
import type { SavedState } from "../utils/savedFilterParams";
import CopyLinkButton from "./CopyLinkButton";
import LinkNote from "./LinkNote";
import SavedFilters from "./SavedFilters";
import ToolbarToggle from "./ToolbarToggle";

/**
 * The collapsible filter drawer above every list table: collapsed by default, open state
 * persisted per view, with an active-filter-count badge on the toggle. The toggle itself is
 * `ToolbarToggle`, shared with any other collapsible toolbar section.
 */
export default function FilterPanel({
  activeFilterCount,
  storageKey,
  children,
  aside,
  trailing,
  link,
  saved,
}: {
  activeFilterCount: number;
  storageKey: string;
  children: ReactNode;
  /** The link to the view: "Copy link" sits beside the toggle, and what was left out of an opened link is said under it. */
  link?: ViewLink;
  /** The page's saved filters, after "Copy link": which page they are of, and the view as they keep it. */
  saved?: { view: FilterView; filters: SavedState };
  /** Rendered in the header row beside the toggle — reachable with the panel collapsed
   *  (e.g. a saved-view picker). */
  aside?: ReactNode;
  /** Rendered at the END of the header row, pushed right (e.g. a row of kind pills). */
  trailing?: ReactNode;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useStoredState(`${storageKey}.filtersOpen`, false, isBoolean);
  const panelId = `${storageKey}-filter-panel`;
  return (
    <div>
      <Group gap="xs" mb={open ? "sm" : 0} wrap="wrap">
        <ToolbarToggle
          icon={<IconFilter size={16} />}
          label={t("common.filter.title")}
          open={open}
          onClick={() => setOpen(!open)}
          count={activeFilterCount}
          controlsId={open ? panelId : undefined}
        />
        {link && <CopyLinkButton link={link} />}
        {saved && <SavedFilters view={saved.view} filters={saved.filters} onSaved={link?.dismissNote} />}
        {aside}
        {trailing && <Group ml="auto">{trailing}</Group>}
      </Group>
      {link && <LinkNote link={link} />}
      {open && (
        <Paper id={panelId} withBorder radius="md" p="sm" bg="var(--mantine-color-default-hover)">
          <Group align="flex-end" gap="sm">
            {children}
          </Group>
        </Paper>
      )}
    </div>
  );
}
