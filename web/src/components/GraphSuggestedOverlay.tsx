import { Anchor, Group, Paper, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { LINK_STYLE, SUGGESTED_SIGN, SUGGESTED_STYLE } from "../utils/catalogGraph";

/** What the lines of suggested links look like: a swatch beside its name; the longer hint is a tooltip, so an entry is one short line. */
function Entry({ action, label, hint }: { action: "ADD" | "REMOVE"; label: string; hint: string }) {
  const look = SUGGESTED_STYLE[action];
  return (
    <Group gap={6} wrap="nowrap" role="listitem" title={hint}>
      <svg width={32} height={10} aria-hidden="true" style={{ flexShrink: 0 }}>
        <line
          x1={0}
          y1={5}
          x2={32}
          y2={5}
          strokeWidth={look.width}
          strokeLinecap="round"
          strokeOpacity={look.opacity}
          strokeDasharray={look.dash}
          style={{ stroke: look.stroke }}
        />
        {action === "REMOVE" && <line x1={0} y1={5} x2={32} y2={5} strokeWidth={1.5} style={{ stroke: LINK_STYLE.REFERENCES.stroke }} />}
      </svg>
      <Text size="xs">{`${SUGGESTED_SIGN[action]} ${label}`}</Text>
    </Group>
  );
}

/**
 * What the switch "Show suggested links" adds besides the lines: its legend, and a quiet note while they load, when they could not be
 * had, and when the server cut them at its limit. LAID OVER the canvas (absolute, in the corner), never in the flow of the page: they
 * come and go with a fetch (also one that a return to the window starts), and nothing may move for them. The container lets the
 * pointer through; only the button of the note takes it.
 */
export default function GraphSuggestedOverlay({
  status,
  truncated,
  onRetry,
}: {
  /** `loading`: the first answer is awaited; `failed`: the last one was an error; none: all is well. */
  status: "loading" | "failed" | null;
  truncated: boolean;
  onRetry: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Stack
      gap={4}
      align="flex-end"
      data-testid="graph-overlay"
      style={{ position: "absolute", right: 8, bottom: 32, zIndex: 5, pointerEvents: "none", maxWidth: "60%" }}
    >
      <div role="status">
        {status !== null && (
          <Paper withBorder radius="sm" px="xs" py={2}>
            <Group gap="xs" wrap="nowrap">
              <Text size="xs" c="dimmed">
                {status === "failed" ? t("graph.suggested.failed") : t("graph.suggested.loading")}
              </Text>
              {status === "failed" && (
                <Anchor component="button" type="button" size="xs" onClick={onRetry} style={{ pointerEvents: "auto" }}>
                  {t("graph.suggested.retry")}
                </Anchor>
              )}
            </Group>
          </Paper>
        )}
        {status === null && truncated && (
          <Paper withBorder radius="sm" px="xs" py={2}>
            <Text size="xs" c="dimmed">
              {t("graph.suggested.truncated")}
            </Text>
          </Paper>
        )}
      </div>
      <Paper withBorder radius="sm" px="xs" py={4}>
        <Group gap="md" wrap="nowrap" role="list" aria-label={t("graph.suggested.legend")}>
          <Entry action="ADD" label={t("graph.legend.suggestedAdd")} hint={t("graph.legend.suggestedAddHint")} />
          <Entry action="REMOVE" label={t("graph.legend.suggestedRemove")} hint={t("graph.legend.suggestedRemoveHint")} />
        </Group>
      </Paper>
    </Stack>
  );
}
