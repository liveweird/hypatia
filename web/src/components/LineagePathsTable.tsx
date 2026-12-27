import { useId, useMemo, useState } from "react";
import { ActionIcon, Anchor, Badge, Button, Group, Stack, Table, Text, Tooltip } from "@mantine/core";
import { IconChevronDown, IconChevronRight } from "@tabler/icons-react";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { LineagePathLevel, LineagePaths } from "../api/lineage";
import { LINEAGE_MAX_DEPTH } from "../utils/limits";
import { placeOf } from "../utils/lineageGraph";
import { endName, endPath, toPathRows, withSomethingToCheck, type PathEnd, type PathRow, type PathStepRow } from "../utils/lineagePaths";
import { lineagePictureLink, resultsToCheckLink } from "../utils/viewLinks";
import DataTable from "./DataTable";
import HintedBadge from "./HintedBadge";
import MarkedName from "./MarkedName";
import PathStepNotes from "./PathStepNotes";

/** A header that says what its column means: a tooltip for the pointer and the keyboard, and its accessible description. */
function HintedHeader({ label, hint }: { label: string; hint: string }) {
  const hintId = useId();
  return (
    <Table.Th>
      <Tooltip label={hint} multiline maw={300} events={{ hover: true, focus: true, touch: true }}>
        <Text component="span" inherit tabIndex={0} aria-describedby={hintId} td="underline dotted">
          {label}
        </Text>
      </Tooltip>
      <span id={hintId} hidden>
        {hint}
      </span>
    </Table.Th>
  );
}

/** One end of a path: its name as a link to its page, its place beneath, and whether the data is followed no further. */
function EndCell({ end, more }: { end: PathEnd; more: "moreUp" | "moreDown" | null }) {
  const { t } = useTranslation();
  return (
    <Table.Td>
      <Stack gap={2} align="flex-start">
        <Anchor component={RouterLink} to={`/assets/${end.id}`} size="sm" fw={500}>
          <MarkedName text={endName(end)} />
        </Anchor>
        <Text size="xs" c="dimmed">
          <MarkedName text={placeOf(end.table)} />
        </Text>
        {more && (
          <Group gap={4}>
            <HintedBadge
              tabStop={false}
              color="gray"
              label={t(more === "moreUp" ? "lineage.paths.moreUp" : "lineage.paths.moreDown")}
              hint={t(more === "moreUp" ? "lineage.paths.moreUpHint" : "lineage.paths.moreDownHint", { max: LINEAGE_MAX_DEPTH })}
            />
          </Group>
        )}
      </Stack>
    </Table.Td>
  );
}

/** What a step to check means, by what its two ends are. */
const STEP_CHECK_HINT: Record<LineagePathLevel, ParseKeys> = {
  TABLE: "lineage.paths.stepCheckHint.TABLE",
  COLUMN: "lineage.paths.stepCheckHint.COLUMN",
};

/** One step: from what to what, what happens to the data, who says so, what is to check there, and at the level of tables which links are behind it. */
function Step({ step, level }: { step: PathStepRow; level: LineagePathLevel }) {
  const { t } = useTranslation();
  const tables = level === "TABLE";
  const what = [
    ...step.facts.transformations.map((value) => t(`catalog.transformation.${value}`)),
    ...(step.facts.unstated ? [t("assets.links.transformationNone")] : []),
  ].join(", ");
  const who = step.facts.provenances.map((value) => t(`catalog.provenance.${value}`)).join(", ");
  return (
    <li>
      <Text size="sm" fw={500}>
        {t("lineage.line.pair", { from: endPath(step.from), to: endPath(step.to) })}
      </Text>
      <Text size="xs">{t("lineage.paths.stepFacts", { what, who })}</Text>
      {step.toCheck.length > 0 && (
        <Group gap={4}>
          {step.toCheck.map((entry) => (
            <HintedBadge
              key={entry.id}
              tabStop={false}
              color="orange"
              label={t("lineage.paths.stepCheck", { name: entry.name })}
              hint={t(STEP_CHECK_HINT[level], { name: entry.name })}
            />
          ))}
        </Group>
      )}
      {tables && (
        <Text size="xs" c="dimmed">
          {t("lineage.paths.stepLinks", { columns: step.facts.columnLinks, tables: step.facts.tableLinks })}
        </Text>
      )}
      {tables && step.facts.columnLinks === 0 && <Text size="xs">{t("lineage.paths.noColumns")}</Text>}
      <PathStepNotes step={step} level={level} />
    </li>
  );
}

/** The ends a row asks the list to be narrowed to; one that is not named stays as it is. */
type Ends = { fromId?: number; toId?: number };

function Row({
  row,
  answer,
  open,
  onToggle,
  showWays,
  onNarrow,
}: {
  row: PathRow;
  answer: LineagePaths;
  open: boolean;
  onToggle: () => void;
  showWays: boolean;
  onNarrow: (ends: Ends) => void;
}) {
  const { t } = useTranslation();
  const detailsId = useId();
  const first = row.nodes[0];
  const last = row.nodes[row.nodes.length - 1];
  const onlyTo = answer.fromId === null && answer.toId !== null;
  const between = row.through.join(" → ");
  const pair = { from: endPath(first), to: endPath(last) };
  return (
    <>
      <Table.Tr>
        <Table.Td>
          <ActionIcon
            aria-label={
              // The ways between two chosen ends differ only in what lies between them.
              showWays || between === ""
                ? t("lineage.paths.open", pair)
                : t("lineage.paths.openThrough", { ...pair, names: between })
            }
            aria-expanded={open}
            aria-controls={open ? detailsId : undefined}
            onClick={onToggle}
          >
            {open ? <IconChevronDown size={16} /> : <IconChevronRight size={16} />}
          </ActionIcon>
        </Table.Td>
        <EndCell end={first} more={row.path.moreUpstream ? "moreUp" : null} />
        <EndCell end={last} more={row.path.moreDownstream ? "moreDown" : null} />
        {!showWays && (
          <Table.Td>
            {between === "" ? t("lineage.paths.direct") : <MarkedName text={between} />}
          </Table.Td>
        )}
        <Table.Td>{row.steps.length}</Table.Td>
        <Table.Td>
          <Group gap={4}>
            {row.transformations.map((value) => (
              <Badge key={value} color="gray" tt="none">
                {t(`catalog.transformation.${value}`)}
              </Badge>
            ))}
            {row.unstated && (
              <Badge color="gray" variant="outline" tt="none">
                {t("assets.links.transformationNone")}
              </Badge>
            )}
          </Group>
        </Table.Td>
        <Table.Td>
          <Text size="sm">
            {row.databases.length > 1
              ? t("lineage.paths.crosses", { names: row.databases.join(" → ") })
              : t("lineage.paths.within", { name: row.databases[0] })}
          </Text>
        </Table.Td>
        {showWays && <Table.Td>{row.path.waysCut ? t("lineage.paths.waysAtLeast", { count: row.path.ways }) : row.path.ways}</Table.Td>}
        <Table.Td>
          {answer.checksLeftOut ? (
            // In words: an empty cell means that nothing was found.
            <Text size="sm" c="dimmed">
              {t("lineage.paths.checkUnknown")}
            </Text>
          ) : (
            <Group gap={4}>
              {row.toCheck.map((entry) => (
                <HintedBadge
                  key={entry.id}
                  tabStop={false}
                  color="orange"
                  label={entry.name}
                  hint={t("lineage.paths.checkBadgeHint", { name: entry.name })}
                />
              ))}
            </Group>
          )}
        </Table.Td>
      </Table.Tr>
      {open && (
        <Table.Tr id={detailsId}>
          <Table.Td colSpan={8}>
            <Stack gap="sm" align="flex-start">
              <Stack gap={6} component="ol" m={0} pl="lg">
                {row.steps.map((step) => (
                  <Step key={`${step.from.id}>${step.to.id}`} step={step} level={answer.level} />
                ))}
              </Stack>
              {row.toCheck.map((entry) => (
                <Anchor
                  key={entry.id}
                  component={RouterLink}
                  to={resultsToCheckLink(entry.key)}
                  size="xs"
                  style={{ overflowWrap: "anywhere" }}
                >
                  {t("lineage.checks.wholeCatalog", { name: entry.name })}
                </Anchor>
              ))}
              <Group gap="xs">
                <Button size="xs" variant="default" component={RouterLink} to={lineagePictureLink(row.nodes, onlyTo)}>
                  {t("lineage.paths.showInPicture")}
                </Button>
                {/* Not offered where it would change nothing: the end is the one asked for already. */}
                {answer.fromId !== first.id && (
                  <Button size="xs" variant="default" onClick={() => onNarrow({ fromId: first.id })}>
                    {t("lineage.paths.onlyFrom", { name: endPath(first) })}
                  </Button>
                )}
                {answer.toId !== last.id && (
                  <Button size="xs" variant="default" onClick={() => onNarrow({ toId: last.id })}>
                    {t("lineage.paths.onlyTo", { name: endPath(last) })}
                  </Button>
                )}
                {(row.path.ways > 1 || row.path.waysCut) && (
                  <Button size="xs" variant="default" onClick={() => onNarrow({ fromId: first.id, toId: last.id })}>
                    {t("lineage.paths.everyWay")}
                  </Button>
                )}
              </Group>
            </Stack>
          </Table.Td>
        </Table.Tr>
      )}
    </>
  );
}

const NONE_OPEN: ReadonlySet<string> = new Set<string>();

/**
 * The paths of an answer, one row each; a row opens on its steps. Which rows are open goes with the answer: derived while
 * rendering, so that a button of an opened row is gone in the same render that brings the next answer. With `only`, the rows
 * with something to check alone, under a line that says of how many, since what is left out must not read as all there is.
 */
export default function LineagePathsTable({
  answer,
  only,
  onNarrow,
}: {
  answer: LineagePaths;
  only: boolean;
  onNarrow: (ends: Ends) => void;
}) {
  const { t } = useTranslation();
  const rows = useMemo(() => toPathRows(answer), [answer]);
  const [opened, setOpened] = useState<{ answer: LineagePaths; keys: ReadonlySet<string> }>({ answer, keys: NONE_OPEN });
  const open = opened.answer === answer ? opened.keys : NONE_OPEN;
  const toggle = (key: string) => {
    const keys = new Set(open);
    if (!keys.delete(key)) keys.add(key);
    setOpened({ answer, keys });
  };
  // With both ends chosen every way is a row of its own, told by what it goes through.
  const showWays = answer.fromId === null || answer.toId === null;
  const shown = only ? withSomethingToCheck(rows) : rows;
  const listed = rows.length;
  const narrowedTo = only && (
    <Text size="sm" role="status">
      {shown.length === 0
        ? t("lineage.paths.onlyToCheckNone", { listed })
        : t("lineage.paths.onlyToCheckCount", { shown: shown.length, listed })}
      {answer.truncated && ` ${t("lineage.paths.onlyToCheckUnlisted")}`}
    </Text>
  );
  if (only && shown.length === 0) return narrowedTo;
  const table = (
    <Table.ScrollContainer minWidth={980}>
      <DataTable label={t("lineage.view.paths")}>
        <Table.Thead>
          <Table.Tr>
            {/* The openers' column has no name of its own: a plain cell, not an empty header. */}
            <Table.Td w={1} />
            <Table.Th>{t("lineage.paths.from")}</Table.Th>
            <Table.Th>{t("lineage.paths.to")}</Table.Th>
            {!showWays && <Table.Th>{t("lineage.paths.through")}</Table.Th>}
            <Table.Th>{t("lineage.paths.steps")}</Table.Th>
            <Table.Th>{t("assets.links.transformation")}</Table.Th>
            <Table.Th>{t("lineage.paths.databases")}</Table.Th>
            {showWays && <HintedHeader label={t("lineage.paths.ways")} hint={t("lineage.paths.waysHint", { max: LINEAGE_MAX_DEPTH })} />}
            <HintedHeader label={t("lineage.paths.check")} hint={t("lineage.paths.checkHint")} />
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {shown.map((row) => (
            <Row
              key={row.key}
              row={row}
              answer={answer}
              open={open.has(row.key)}
              onToggle={() => toggle(row.key)}
              showWays={showWays}
              onNarrow={onNarrow}
            />
          ))}
        </Table.Tbody>
      </DataTable>
    </Table.ScrollContainer>
  );
  return (
    <>
      {narrowedTo}
      {table}
    </>
  );
}
