import { useState, type ReactNode } from "react";
import { Badge, Button, Group, Stack, Tooltip } from "@mantine/core";
import { IconPlayerPlay, IconTerminal2, IconX } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { MAX_QUERY_LENGTH } from "../api/queries";
import type { QueryDiagnostic } from "../utils/queryDiagnostics";
import CatalogQueryEditor from "./CatalogQueryEditor";
import ToolbarToggle from "./ToolbarToggle";

/**
 * The graph's collapsible query section: the shared editor with Run and Clear. `applied` is the query now
 * narrowing the graph; its badge shows on the toggle even while the section is closed.
 */
export default function GraphQueryBar({
  draft,
  onChange,
  applied,
  onRun,
  onClear,
  refused,
  beside,
}: {
  draft: string;
  onChange: (value: string) => void;
  applied: string;
  onRun: () => void;
  onClear: () => void;
  refused: QueryDiagnostic[];
  /** Stands in the row of the toggle, which has room: a row of its own would push the canvas down. */
  beside?: ReactNode;
}) {
  const { t } = useTranslation();
  // A query that arrived in the address is shown, not hidden behind a toggle: with the page, and when it changes on a page that is
  // open (a link, saved filters).
  const [open, setOpen] = useState(applied !== "");
  const [seen, setSeen] = useState(applied);
  if (seen !== applied) {
    setSeen(applied);
    if (applied !== "") setOpen(true);
  }
  const canRun = draft.length <= MAX_QUERY_LENGTH;
  return (
    <Stack gap="xs">
      <Group>
        <ToolbarToggle
          icon={<IconTerminal2 size={16} />}
          label={t("graph.query.title")}
          open={open}
          onClick={() => setOpen(!open)}
          controlsId={open ? "graph-query" : undefined}
          extra={
            applied !== "" && (
              <Badge size="sm" variant="light" color="gray" tt="none">
                {t("graph.query.applied")}
              </Badge>
            )
          }
        />
        {beside}
      </Group>
      {open && (
        <div id="graph-query">
          <CatalogQueryEditor
            value={draft}
            onChange={onChange}
            onRun={() => canRun && onRun()}
            refused={refused}
            ariaLabel={t("queries.editorLabel")}
            placeholder={t("queries.placeholder")}
            actions={
              <Group gap="xs" wrap="nowrap">
                <Tooltip label={t("queries.runHint", { key: /Mac/.test(navigator.platform) ? "⌘" : "Ctrl" })}>
                  <Button leftSection={<IconPlayerPlay size={14} />} onClick={onRun} disabled={!canRun}>
                    {t("queries.run")}
                  </Button>
                </Tooltip>
                <Button
                  variant="default"
                  leftSection={<IconX size={14} />}
                  onClick={onClear}
                  disabled={draft === "" && applied === ""}
                >
                  {t("graph.query.clear")}
                </Button>
              </Group>
            }
          />
        </div>
      )}
    </Stack>
  );
}
