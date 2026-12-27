import { useId, useState } from "react";
import { Anchor, Button, Stack, Text } from "@mantine/core";
import { IconChevronDown, IconChevronRight } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { ClassificationMarks } from "../utils/lineageColours";
import { columnLabel, type LineageModel, type LineageSelection } from "../utils/lineageGraph";
import { resultsToCheckLink } from "../utils/viewLinks";

/** How many results are listed; the rest are counted. */
const LIST_LIMIT = 200;

/** Pairs as buttons that select them, at most [LIST_LIMIT]. */
function PairList({
  model,
  labels,
  pairs,
  labelledBy,
  onSelect,
}: {
  model: LineageModel;
  labels: ReadonlyMap<number, string>;
  pairs: ClassificationMarks["checks"];
  labelledBy?: string;
  onSelect: (selection: LineageSelection) => void;
}) {
  const { t } = useTranslation();
  return (
    <>
      <Stack
        gap={2}
        component="ul"
        aria-labelledby={labelledBy}
        m={0}
        p={0}
        style={{ listStyle: "none", maxHeight: 220, overflowY: "auto" }}
      >
        {pairs.slice(0, LIST_LIMIT).map(({ flow, pair }) => (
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
      {pairs.length > LIST_LIMIT && (
        <Text size="xs" c="dimmed">
          {t("lineage.flows.more", { shown: LIST_LIMIT, total: pairs.length })}
        </Text>
      )}
    </>
  );
}

/**
 * The results that lack the classification drawn, each with the column it is made from: the way to every warning by keyboard and
 * screen reader. Closed at first, as the list of flows is. A hint, not a verdict: nothing here is a violation. Those that somebody
 * has said do not need it are listed apart, so that the decision can be reached and taken back.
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
  const { checks, checkedColumns, decided } = marks;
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
              <PairList model={model} labels={labels} pairs={checks} onSelect={onSelect} />
            </>
          )}
          {decided.length > 0 && (
            <>
              <Text size="xs" fw={600} mt="xs" id={`${listId}-decided`} style={{ overflowWrap: "anywhere" }}>
                {t("lineage.checks.decidedTitle", { name, count: new Set(decided.map(({ pair }) => pair.toId)).size })}
              </Text>
              <PairList model={model} labels={labels} pairs={decided} labelledBy={`${listId}-decided`} onSelect={onSelect} />
            </>
          )}
          {model.lineage.linksTruncated && (
            <Text size="xs" c="dimmed">
              {t("lineage.color.partial")}
            </Text>
          )}
          {marks.classification && (
            <Anchor component={RouterLink} to={resultsToCheckLink(marks.classification.key)} size="xs" style={{ overflowWrap: "anywhere" }}>
              {t("lineage.checks.wholeCatalog", { name })}
            </Anchor>
          )}
        </Stack>
      )}
    </Stack>
  );
}
