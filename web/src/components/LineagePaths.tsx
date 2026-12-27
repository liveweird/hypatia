import type { RefObject } from "react";
import { Alert, Box, Button, Group, SegmentedControl, Stack, Switch, Text } from "@mantine/core";
import { keepPreviousData, useQuery, useQueryClient } from "@tanstack/react-query";
import { IconArrowsSplit2 } from "@tabler/icons-react";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { listAssets, type AssetKind } from "../api/assets";
import { ApiError } from "../api/http";
import { getLineagePaths, type LineagePathLevel, type LineagePathParams, type LineagePaths as Answer } from "../api/lineage";
import { useAskedWithFilter } from "../hooks/useAskedWithFilter";
import { useFocusAfterRemoval } from "../hooks/useFocusAfterRemoval";
import { FILTER_TEXT_MAX_LENGTH } from "../hooks/useStoredState";
import { LINEAGE_MAX_DEPTH, LINEAGE_MAX_PATHS } from "../utils/limits";
import { useEndNames } from "../hooks/useEndNames";
import { endOf, endPath } from "../utils/lineagePaths";
import { loadErrorMessage } from "../utils/saveError";
import EmptyState from "./EmptyState";
import LineagePathsTable from "./LineagePathsTable";
import LoadingBlock from "./LoadingBlock";
import SearchPicker, { type PickedOption } from "./SearchPicker";

const LEVELS: ReadonlyArray<LineagePathLevel> = ["TABLE", "COLUMN"];
const LEVEL_LABEL: Record<LineagePathLevel, ParseKeys> = { TABLE: "graph.level.TABLE", COLUMN: "graph.level.COLUMN" };

/** What an answer was asked: nothing, one end, or both. */
type Question = "everything" | "from" | "to" | "between";

function questionOf(answer: Answer): Question {
  if (answer.fromId !== null) return answer.toId === null ? "from" : "between";
  return answer.toId === null ? "everything" : "to";
}

/** The ends an answer was asked about, as sentences name them. */
function namesOf(answer: Answer) {
  const name = (id: number | null) => {
    if (id === null) return "";
    const end = endOf(answer, id);
    return end ? endPath(end) : `#${id}`;
  };
  const from = name(answer.fromId);
  const to = name(answer.toId);
  return { from, to, name: from || to };
}

const ABOUT: Record<Question, ParseKeys> = {
  everything: "lineage.paths.about.everything",
  from: "lineage.paths.about.from",
  to: "lineage.paths.about.to",
  between: "lineage.paths.about.between",
};

const TRUNCATED: Record<Question, ParseKeys> = {
  everything: "lineage.paths.truncated",
  from: "lineage.paths.truncatedEnd",
  to: "lineage.paths.truncatedEnd",
  between: "lineage.paths.truncatedBetween",
};

/** How many tables, and how many columns, a picker offers at a time. */
const END_OPTIONS = 20;

/** The shortest term that searches columns too: one letter would match a column of nearly every table. */
const COLUMN_TERM_MIN = 2;

/** Under which the searches of both pickers are cached, by term. */
const PATH_ENDS = ["assets", "lineagePathEnds"] as const;

/** An offered end. Its kind stays in the cache of the search: the picker hands back a value and a label only. */
type EndOption = PickedOption & { kind: AssetKind };

/** For a sentence that holds a whole path, which has no space to break at on a phone. */
const WRAP = { overflowWrap: "anywhere" } as const;

/**
 * The tables of the whole catalog that take part in lineage, also through their columns, by path, and after them, for a term long
 * enough, the columns that do, by path too.
 */
async function searchEnds(term: string): Promise<EndOption[]> {
  const kinds: AssetKind[] = [...term].length < COLUMN_TERM_MIN ? ["TABLE"] : ["TABLE", "COLUMN"];
  const found = await Promise.all(
    kinds.map((kind) => listAssets({ kind, linked: "DERIVED_FROM", q: term || undefined, sort: "path", page: 1, pageSize: END_OPTIONS })),
  );
  return found.flatMap((answer) => answer.items.map((asset) => ({ value: String(asset.id), label: asset.path, kind: asset.kind })));
}

/** That the answer read an end as something other than what was chosen: a column as its table, a table as its columns. */
function EndNote({ named, id }: { named: Answer | undefined; id: number | null }) {
  const { t } = useTranslation();
  const end = named && id !== null ? endOf(named, id) : undefined;
  if (!named || !end) return null;
  const asTable = named.level === "TABLE" && end.column !== null;
  const asColumns = named.level === "COLUMN" && end.column === null;
  if (!asTable && !asColumns) return null;
  return (
    <Text size="xs" c="dimmed" style={WRAP}>
      {t(asTable ? "lineage.paths.columnAsTable" : "lineage.paths.tableAsColumns", { name: endPath(end) })}
    </Text>
  );
}

function EndPicker({
  side,
  picked,
  onPick,
}: {
  side: "from" | "to";
  picked: PickedOption | null;
  onPick: (picked: PickedOption | null) => void;
}) {
  const { t } = useTranslation();
  const from = side === "from";
  return (
    <Box w={{ base: "100%", sm: 360 }}>
      <SearchPicker
        label={t(from ? "lineage.paths.from" : "lineage.paths.to")}
        placeholder={t(from ? "lineage.paths.fromAny" : "lineage.paths.toAny")}
        clearLabel={t(from ? "lineage.paths.clearFrom" : "lineage.paths.clearTo")}
        noMatchLabel={t("assets.links.noMatch")}
        queryKey={PATH_ENDS}
        search={searchEnds}
        picked={picked}
        onPick={onPick}
        maxLength={FILTER_TEXT_MAX_LENGTH}
        lazy
      />
    </Box>
  );
}

/** A failed read, by what can be done about it. */
function PathsError({
  error,
  asked,
  onClearEnds,
  onRetry,
}: {
  error: Error;
  asked: boolean;
  onClearEnds: () => void;
  onRetry: () => void;
}) {
  const { t } = useTranslation();
  const status = error instanceof ApiError ? error.status : undefined;
  if (status === 429) {
    return (
      <Alert color="orange" variant="light" title={t("lineage.paths.loadFailed")}>
        <Stack gap="xs" align="flex-start">
          <Text size="sm">{t("lineage.paths.busy")}</Text>
          <Button size="xs" variant="default" onClick={onRetry}>
            {t("lineage.paths.retry")}
          </Button>
        </Stack>
      </Alert>
    );
  }
  const endError = asked && (status === 404 || status === 400);
  return (
    <Alert color="red" variant="light" title={t(endError && status === 404 ? "lineage.paths.goneTitle" : "lineage.paths.loadFailed")}>
      {endError ? (
        <Stack gap="xs" align="flex-start">
          <Text size="sm">{t(status === 404 ? "lineage.focus.gone" : "lineage.paths.notTable")}</Text>
          <Button size="xs" variant="default" onClick={onClearEnds}>
            {t("lineage.paths.clearEnds")}
          </Button>
        </Stack>
      ) : (
        loadErrorMessage(error, t)
      )}
    </Alert>
  );
}

/** No path, and nothing was left out: what that says about the question, and where to look instead. */
function NoPaths({ answer, narrowed, onToTables }: { answer: Answer; narrowed: boolean; onToTables: () => void }) {
  const { t } = useTranslation();
  const question = questionOf(answer);
  const names = namesOf(answer);
  const columns = answer.level === "COLUMN";
  let label: string;
  let hint: string | undefined;
  if (question === "everything") {
    label = t(columns ? "lineage.paths.empty.noColumnLinks" : narrowed ? "lineage.empty.database" : "lineage.empty.catalog");
    hint = t(narrowed ? "lineage.empty.databaseHint" : "lineage.empty.catalogHint");
  } else if (question === "between") {
    label = t("lineage.paths.empty.between", names);
    hint = t("lineage.paths.empty.betweenHint", { max: LINEAGE_MAX_DEPTH });
  } else {
    label = t(question === "from" ? "lineage.paths.empty.from" : "lineage.paths.empty.to", { name: names.name });
  }
  return (
    <Stack gap={0} align="center" style={WRAP}>
      <EmptyState icon={IconArrowsSplit2} label={label} hint={columns ? t("lineage.paths.empty.columnsHint") : hint} />
      {columns && (
        <Button size="xs" variant="default" onClick={onToTables}>
          {t("lineage.paths.toTables")}
        </Button>
      )}
    </Stack>
  );
}

/** The table with the sentence above it, or what stands in its place. */
function PathsAnswer({
  answer,
  narrowed,
  toCheckOnly,
  onToTables,
  onNarrow,
}: {
  answer: Answer;
  narrowed: boolean;
  toCheckOnly: boolean;
  onToTables: () => void;
  onNarrow: (ends: { fromId?: number; toId?: number }) => void;
}) {
  const { t } = useTranslation();
  const question = questionOf(answer);
  const none = answer.paths.length === 0;
  let title: ParseKeys = "lineage.paths.truncatedTitle";
  let text = TRUNCATED[question];
  if (none && question === "everything") {
    title = "lineage.paths.tooLargeTitle";
    text = "lineage.paths.tooLarge";
  } else if (none) {
    text = "lineage.paths.truncatedNone";
  }
  const truncated = answer.truncated && (
    <Alert color="orange" variant="light" title={t(title)}>
      {t(text, { max: LINEAGE_MAX_PATHS })}
    </Alert>
  );
  // Nothing listed and something left out: the alert alone, since an empty state would say that there is nothing.
  if (none) return truncated || <NoPaths answer={answer} narrowed={narrowed} onToTables={onToTables} />;
  return (
    <Stack gap="sm">
      {truncated}
      {answer.checksLeftOut && (
        <Alert color="gray" variant="light" title={t("lineage.paths.checksLeftOutTitle")}>
          {t("lineage.paths.checksLeftOut")}
        </Alert>
      )}
      {answer.checksLeftOut && toCheckOnly && <Text size="sm">{t("lineage.paths.onlyToCheckUnknown")}</Text>}
      <Text size="sm" style={WRAP}>
        {t(ABOUT[question], namesOf(answer))} {t(answer.level === "TABLE" ? "lineage.paths.about.tables" : "lineage.paths.about.columns")}
      </Text>
      <LineagePathsTable answer={answer} only={toCheckOnly && !answer.checksLeftOut} onNarrow={onNarrow} />
    </Stack>
  );
}

/**
 * The paths data takes, as a list. The level and the two ends are the address's; with no end chosen the database of the filters
 * narrows what is listed.
 */
export default function LineagePaths({
  databaseId,
  level,
  fromId,
  toId,
  toCheckOnly,
  controls,
  onChange,
}: {
  databaseId: number | null;
  level: LineagePathLevel;
  fromId: number | null;
  toId: number | null;
  /** Only the listed paths with something to check; the request is the same either way. */
  toCheckOnly: boolean;
  /** The page's own: what stands above the view it shows, where the keyboard goes when what had it has left the page. */
  controls: RefObject<HTMLDivElement | null>;
  onChange: (patch: { level?: LineagePathLevel; fromId?: number | null; toId?: number | null; toCheckOnly?: boolean }) => void;
}) {
  const { t } = useTranslation();
  const asked = fromId !== null || toId !== null;
  const params: LineagePathParams = asked
    ? { level, fromId: fromId ?? undefined, toId: toId ?? undefined }
    : { level, databaseId: databaseId ?? undefined };
  const paths = useQuery({
    // Under `graph`, so that imports, link changes and decisions refresh it.
    queryKey: ["graph", "lineagePaths", params],
    queryFn: () => getLineagePaths(params),
    placeholderData: keepPreviousData,
  });
  const stale = paths.isPlaceholderData;
  // The pickers are named only by an answer to what the address asks now, never by the previous one.
  const named = stale ? undefined : paths.data;
  const narrowed = useAskedWithFilter(params.databaseId !== undefined, stale);
  const { nameOf, remember } = useEndNames(paths.data);
  const keep = useFocusAfterRemoval(controls);
  const queryClient = useQueryClient();
  /** Whether a search offered this value as a column. */
  const offeredAsColumn = (value: string) =>
    queryClient
      .getQueriesData<EndOption[]>({ queryKey: PATH_ENDS })
      .some(([, found]) => found?.some((option) => option.value === value && option.kind === "COLUMN"));
  // For a button that the change it asks for takes off the page.
  const changeAndKeep: typeof onChange = (patch) => {
    keep();
    onChange(patch);
  };
  /** What a picker holds: the end by its name, or by its number while nothing has named it. */
  const pickedEnd = (id: number | null) => (id === null ? null : { value: String(id), label: nameOf(id) ?? `#${id}` });
  const pick = (side: "fromId" | "toId") => (option: PickedOption | null) => {
    if (option === null) {
      // The button that cleared it goes with the value.
      changeAndKeep({ [side]: null });
      return;
    }
    remember(Number(option.value), option.label);
    // A column is shown as itself only among paths of columns; a table is read at either level.
    onChange({ [side]: Number(option.value), ...(offeredAsColumn(option.value) && { level: "COLUMN" as const }) });
  };

  let content = null;
  if (paths.isLoading) content = <LoadingBlock />;
  else if (paths.isError) {
    content = (
      <PathsError
        error={paths.error}
        asked={asked}
        onClearEnds={() => changeAndKeep({ fromId: null, toId: null })}
        onRetry={() => {
          keep();
          void paths.refetch();
        }}
      />
    );
  } else if (paths.data) {
    content = (
      // The previous answer stays up while the next one loads: it is dimmed and announced as busy.
      <Box aria-busy={stale} style={{ opacity: stale ? 0.5 : 1 }}>
        <PathsAnswer answer={paths.data} narrowed={narrowed} toCheckOnly={toCheckOnly} onToTables={() => changeAndKeep({ level: "TABLE" })} onNarrow={changeAndKeep} />
      </Box>
    );
  }

  return (
    <Stack gap="sm">
      <Stack gap={4}>
        {/* Takes the keyboard when a button near it has taken itself away. */}
        <Group gap="sm" align="flex-end" ref={controls} tabIndex={-1}>
          <EndPicker side="from" picked={pickedEnd(fromId)} onPick={pick("fromId")} />
          <Button variant="default" disabled={!asked} onClick={() => onChange({ fromId: toId, toId: fromId })}>
            {t("lineage.paths.swap")}
          </Button>
          <EndPicker side="to" picked={pickedEnd(toId)} onPick={pick("toId")} />
        </Group>
        <Text size="xs" c="dimmed">
          {t("lineage.paths.pickHint")}
        </Text>
        <EndNote named={named} id={fromId} />
        <EndNote named={named} id={toId} />
      </Stack>
      <Group>
        <SegmentedControl
          size="xs"
          aria-label={t("graph.level.label")}
          value={level}
          onChange={(value) => onChange({ level: LEVELS.find((l) => l === value) ?? "TABLE" })}
          data={LEVELS.map((l) => ({ value: l, label: t(LEVEL_LABEL[l]) }))}
        />
        <Switch
          size="sm"
          label={t("lineage.paths.onlyToCheck")}
          checked={toCheckOnly}
          onChange={(event) => onChange({ toCheckOnly: event.currentTarget.checked })}
        />
      </Group>
      {content}
    </Stack>
  );
}
