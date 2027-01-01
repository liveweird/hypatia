import { Anchor, Group, Paper, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { GRAPH_POSITION_LIMIT_TYPE } from "../api/graphPositions";
import { ApiError } from "../api/http";

/**
 * What went wrong with the person's arrangement, laid over the corner of the canvas like the note of the suggested links: the
 * canvas does not move for it, and nothing is tried again by itself.
 */
export default function GraphArrangementNote({
  loadFailed,
  saveError,
  onRetryLoad,
  onRetrySave,
}: {
  loadFailed: boolean;
  /** A save or a reset that failed. */
  saveError: unknown;
  onRetryLoad: () => void;
  onRetrySave: () => void;
}) {
  const { t } = useTranslation();
  const full = saveError instanceof ApiError && saveError.type === GRAPH_POSITION_LIMIT_TYPE;
  // Only a full level asks for something other than another try. The app's sentence about a busy database would name the wrong thing:
  // what was held are the person's own positions.
  const saveMessage = full ? t("graph.arrange.limit") : t("graph.arrange.saveFailed");
  return (
    <div role="status" style={{ maxWidth: "min(360px, 100%)", pointerEvents: "auto" }}>
      {(loadFailed || saveError !== null) && (
        <Paper withBorder radius="sm" px="xs" py={4}>
          <Group gap="xs">
            <Text size="xs">{loadFailed ? t("graph.arrange.loadFailed") : saveMessage}</Text>
            <Anchor component="button" type="button" size="xs" fw={600} onClick={loadFailed ? onRetryLoad : onRetrySave}>
              {t("graph.arrange.retry")}
            </Anchor>
          </Group>
        </Paper>
      )}
    </div>
  );
}
