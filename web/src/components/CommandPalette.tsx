import { useNavigate } from "react-router-dom";
import { useTranslation } from "react-i18next";
import { ActionIcon, Kbd, Text, UnstyledButton } from "@mantine/core";
import { useOs } from "@mantine/hooks";
import { Spotlight, type SpotlightActionGroupData } from "@mantine/spotlight";
import { IconActivity, IconPlus, IconSearch } from "@tabler/icons-react";
import { isAdmin } from "../api/session";
import { setTelemetryPanelOpen, useTelemetryPanelOpen } from "../hooks/useTelemetryPanel";
import { useToadieRead } from "../hooks/useToadieReading";
import { ACCOUNT_NAV, sectionsFor } from "../utils/navigation";
import { palette, paletteStore } from "../utils/commandPalette";
import classes from "../theme.module.css";

/**
 * The command palette: ⌘K / Ctrl K, or the search-looking trigger in the header. Two groups —
 * every page the session may see (the same nav model as the sidebar plus the account leaves)
 * and the quick actions that still exist. Renders BOTH the trigger and the Spotlight, mounted
 * once in the shell header. No `highlightQuery`: it splits a label into `<mark>` + text
 * fragments, and tests/e2e locate results by their full name.
 */
export default function CommandPalette() {
  const { t } = useTranslation();
  const telemetryOpen = useTelemetryPanelOpen();
  const navigate = useNavigate();
  const os = useOs();
  const toadieRead = useToadieRead() === true;

  const go = (to: string) => {
    palette.close();
    navigate(to);
  };

  const pages: SpotlightActionGroupData = {
    group: t("appShell.palette.groupPages"),
    actions: [...sectionsFor(isAdmin(), toadieRead).flatMap((section) => section.items), ...ACCOUNT_NAV].map((leaf) => {
      const Icon = leaf.icon;
      return {
        id: `page:${leaf.to}`,
        label: t(leaf.label),
        leftSection: <Icon size={18} stroke={1.5} />,
        onClick: () => go(leaf.to),
      };
    }),
  };
  const actions: SpotlightActionGroupData[] = isAdmin()
    ? [
        {
          group: t("appShell.palette.groupActions"),
          actions: [
            {
              id: "action:new-user",
              label: t("users.createUser"),
              leftSection: <IconPlus size={18} stroke={1.5} />,
              onClick: () => go("/users/new"),
            },
            {
              // The same flag as the account menu's item.
              id: "action:telemetry-panel",
              label: telemetryOpen ? t("telemetry.palette.hide") : t("telemetry.palette.show"),
              keywords: t("telemetry.palette.keywords").split(" "),
              leftSection: <IconActivity size={18} stroke={1.5} />,
              onClick: () => {
                palette.close();
                setTelemetryPanelOpen(!telemetryOpen);
              },
            },
          ],
        },
      ]
    : [];

  const shortcut = os === "macos" ? "⌘ K" : "Ctrl K";
  const placeholder = t("appShell.palette.placeholder");
  return (
    <>
      {/* No aria-label: the visible placeholder and shortcut ARE the accessible name (WCAG 2.5.3, axe
          label-content-name-mismatch); only the icon-only narrow-screen trigger below needs one. */}
      <UnstyledButton className={classes.paletteTrigger} visibleFrom="sm" onClick={palette.open}>
        <IconSearch size={16} />
        <Text component="span" size="sm" inherit>
          {placeholder}
        </Text>
        <Kbd size="xs">{shortcut}</Kbd>
      </UnstyledButton>
      <ActionIcon hiddenFrom="sm" size="lg" aria-label={t("appShell.palette.open")} onClick={palette.open}>
        <IconSearch size={18} />
      </ActionIcon>
      <Spotlight
        store={paletteStore}
        shortcut="mod + K"
        actions={[pages, ...actions]}
        nothingFound={t("appShell.palette.nothingFound")}
        scrollable
        maxHeight={420}
        searchProps={{
          leftSection: <IconSearch size={18} stroke={1.5} />,
          placeholder,
        }}
      />
    </>
  );
}
