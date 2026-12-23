import { useId, useState } from "react";
import { Anchor, Button, Stack, Text } from "@mantine/core";
import { IconChevronDown, IconChevronRight } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { ClassificationMarks } from "../utils/lineageColours";
import { columnLabel, type LineageModel, type LineageSelection } from "../utils/lineageGraph";

/** How many results are listed; the rest are counted. */
const LIST_LIMIT = 200;

/**
 * The results that lack the classification drawn, each with the column it is made from: the way to every warning by keyboard and
 * screen reader. Closed at first, as the list of flows is. A hint, not a verdict: nothing here is a violation.
 */
export default function LineageChecks({
  model,
  labels,
  marks,
  name,
  onSelect,
}: {
  model: LineageModel;
  labels: ReadonlyMap<number, string>;
  marks: ClassificationMarks;
  /** What the classification is called. */
  name: string;
  onSelect: (selection: LineageSelection) => void;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const listId = useId();
  const { checks, checkedColumns } = marks;
  // Results are counted, as on the boxes and in the select; each pair that leads to one is listed.
  const title = t("lineage.checks.title", { count: checkedColumns.size });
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
        <Stack gap={4} id={listId} align="flex-start">
          {checks.length === 0 ? (
            <Text size="xs">{t("lineage.checks.none")}</Text>
          ) : (
            <>
              <Text size="xs" c="dimmed">
                {t("lineage.checks.hint", { name })}
              </Text>
              <Stack gap={2} component="ul" m={0} p={0} style={{ listStyle: "none", maxHeight: 220, overflowY: "auto" }}>
                {checks.slice(0, LIST_LIMIT).map(({ flow, pair }) => (
                  <li key={pair.id}>
                    <Anchor
                      component="button"
                      type="button"
                      size="xs"
                      ta="left"
                      style={{ overflowWrap: "anywhere" }}
                      onClick={() => onSelect({ kind: "pair", flow: flow.id, pair: pair.id })}
                    >
                      {t("lineage.line.pair", {
                        from: columnLabel(model, pair.fromId, labels),
                        to: columnLabel(model, pair.toId, labels),
                      })}
                    </Anchor>
                  </li>
                ))}
              </Stack>
            </>
          )}
          {checks.length > LIST_LIMIT && (
            <Text size="xs" c="dimmed">
              {t("lineage.flows.more", { shown: LIST_LIMIT, total: checks.length })}
            </Text>
          )}
          {model.lineage.linksTruncated && (
            <Text size="xs" c="dimmed">
              {t("lineage.color.partial")}
            </Text>
          )}
        </Stack>
      )}
    </Stack>
  );
}
