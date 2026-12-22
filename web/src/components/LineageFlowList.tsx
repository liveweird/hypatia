import { useId, useState } from "react";
import { Anchor, Button, Stack, Text } from "@mantine/core";
import { IconChevronDown, IconChevronRight } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { LineageModel } from "../utils/lineageGraph";

/** How many flows are listed; the rest are counted. */
const LIST_LIMIT = 200;

/**
 * Every line of the picture as a list: the way to a line by keyboard and screen reader, which cannot reach the lines on the canvas.
 * Closed at first, so that it is one tab stop.
 */
export default function LineageFlowList({
  model,
  labels,
  onSelect,
}: {
  model: LineageModel;
  labels: ReadonlyMap<number, string>;
  onSelect: (flowId: string) => void;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const listId = useId();
  const flows = [...model.flows.values()];
  if (flows.length === 0) return null;
  const title = t("lineage.flows.title", { count: flows.length });
  return (
    <Stack gap={4} component="section" aria-label={title} align="flex-start">
      <Button
        size="xs"
        variant="default"
        leftSection={open ? <IconChevronDown size={14} /> : <IconChevronRight size={14} />}
        aria-expanded={open}
        aria-controls={open ? listId : undefined}
        onClick={() => setOpen(!open)}
      >
        {title}
      </Button>
      {open && (
        <Stack gap={4} id={listId}>
          <Text size="xs" c="dimmed">
            {t("lineage.flows.hint")}
          </Text>
          <Stack gap={2} component="ul" m={0} p={0} style={{ listStyle: "none", maxHeight: 220, overflowY: "auto" }}>
            {flows.slice(0, LIST_LIMIT).map((flow) => (
              <li key={flow.id}>
                <Anchor component="button" type="button" size="xs" ta="left" onClick={() => onSelect(flow.id)}>
                  {t("lineage.flows.item", { from: labels.get(flow.fromId), to: labels.get(flow.toId), columns: flow.columnLinks })}
                </Anchor>
              </li>
            ))}
          </Stack>
          {flows.length > LIST_LIMIT && (
            <Text size="xs" c="dimmed">
              {t("lineage.flows.more", { shown: LIST_LIMIT, total: flows.length })}
            </Text>
          )}
        </Stack>
      )}
    </Stack>
  );
}
