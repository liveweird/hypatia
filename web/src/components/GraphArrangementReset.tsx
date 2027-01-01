import { useId, useState } from "react";
import { Button, Tooltip } from "@mantine/core";
import { IconArrowBackUp } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { Graph } from "../api/graph";
import type { useGraphPositions } from "../hooks/useGraphPositions";
import { arrangedOnScreen } from "../utils/graphArrangement";
import ConfirmActionModal from "./ConfirmActionModal";

/**
 * "Back to automatic layout": forgets what is kept, at this level, of every arranged database on the graph, boxes that are not
 * shown included, after asking. It is always there, so that nothing jumps; with nothing to forget it keeps the focus, does
 * nothing and says why.
 */
export default function GraphArrangementReset({
  graph,
  arrangement,
}: {
  /** The graph on screen; none while it loads, is being replaced or failed. */
  graph: Graph | undefined;
  arrangement: ReturnType<typeof useGraphPositions>;
}) {
  const { t } = useTranslation();
  const [asking, setAsking] = useState(false);
  const hintId = useId();
  const arranged = graph && arrangement.phase === "ready" ? arrangedOnScreen(graph, arrangement.positions) : null;
  let reason: string | null = null;
  if (arrangement.phase === "loading") reason = t("graph.arrange.reading");
  else if (arrangement.phase === "loadError") reason = t("graph.arrange.unread");
  else if (!arranged) reason = t("graph.arrange.notReady");
  else if (arranged.boxes === 0) reason = t("graph.arrange.none");
  const blocked = reason !== null;
  return (
    <>
      <Tooltip label={reason} disabled={!blocked} multiline maw={300} events={{ hover: true, focus: true, touch: true }}>
        <div>
          <Button
            size="xs"
            variant="default"
            leftSection={<IconArrowBackUp size={14} />}
            onClick={() => {
              if (!blocked) setAsking(true);
            }}
            aria-disabled={blocked || undefined}
            aria-describedby={blocked ? hintId : undefined}
            styles={blocked ? { root: { opacity: 0.5, cursor: "default" } } : undefined}
          >
            {t("graph.arrange.reset")}
          </Button>
          <span id={hintId} hidden>
            {reason}
          </span>
        </div>
      </Tooltip>
      <ConfirmActionModal
        opened={asking && !blocked}
        onClose={() => setAsking(false)}
        title={t("graph.arrange.resetTitle")}
        message={t("graph.arrange.resetBody", { count: arranged?.boxes ?? 0, hidden: arranged?.hidden ?? 0 })}
        cancelLabel={t("common.action.cancel")}
        confirmLabel={t("graph.arrange.resetConfirm")}
        onConfirm={() => {
          setAsking(false);
          if (arranged) arrangement.reset(arranged.databaseIds);
        }}
      />
    </>
  );
}
