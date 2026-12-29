import { useRef } from "react";
import { Alert, Box, Button, Checkbox, Group, SegmentedControl, Select, Stack, Table, Text } from "@mantine/core";
import { IconUserQuestion } from "@tabler/icons-react";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import type { Asset } from "../api/assets";
import {
  OWNER_QUESTION_STATES,
  listOwnerQuestions,
  type OwnerQuestion,
  type OwnerQuestionParams,
  type OwnerQuestionState,
} from "../api/ownerQuestions";
import AssetName from "../components/AssetName";
import DataTable from "../components/DataTable";
import EmptyState from "../components/EmptyState";
import FilterPanel from "../components/FilterPanel";
import LoadingBlock from "../components/LoadingBlock";
import MarkedName from "../components/MarkedName";
import OwnerQuestionsBulkBar from "../components/OwnerQuestionsBulkBar";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import TimeAgo from "../components/TimeAgo";
import { useAskedWithFilter } from "../hooks/useAskedWithFilter";
import { useDatabaseFilter } from "../hooks/useDatabaseFilter";
import { useFocusAfterRemoval, focusIsLost } from "../hooks/useFocusAfterRemoval";
import { OWNER_QUESTIONS_KEY } from "../hooks/useOwnerAnswer";
import { useOwnerQuestionsBulk, type ChosenQuestion } from "../hooks/useOwnerQuestionsBulk";
import { useLastPageFallback, usePagedSort } from "../hooks/usePagedSort";
import { useResultsSelection } from "../hooks/useResultsBulk";
import { useFocusAfterRowLeft, useRowFocus } from "../hooks/useRowFocus";
import { useToadieRead } from "../hooks/useToadieReading";
import { useViewFilters, type ViewFilters } from "../hooks/useViewFilters";
import { OWNER_QUESTION_FIELDS } from "../utils/filterFields";
import { loadErrorMessage } from "../utils/saveError";
import { toadieTeamText } from "../utils/toadieEntity";

const SETTINGS_KEY = "ownerQuestions";

const WRAP = { overflowWrap: "anywhere" } as const;

/** An asset of the list has both owners and they differ: the server reads them in one statement with the question. */
type Question = Asset & { owner: NonNullable<Asset["owner"]>; toadieOwner: NonNullable<Asset["toadieOwner"]> };

const isQuestion = (asset: Asset): asset is Question => asset.owner !== null && asset.toadieOwner !== null;

const pairOf = (row: Question) => ({ ownerId: row.owner.id, toadieOwnerId: row.toadieOwner.owner.id });

/** A row is the asset and the pair: with other owners it is another question, which nobody has chosen yet. */
const keyOf = (row: Question) => `${row.id}:${row.owner.id}:${row.toadieOwner.owner.id}`;

const chosenOf = (row: Question): ChosenQuestion => ({ key: keyOf(row), assetId: row.id, pair: pairOf(row) });

/** Which of the two lists, and what narrows it. */
function QuestionFilters({ state }: { state: ViewFilters<typeof OWNER_QUESTION_FIELDS> }) {
  const { t } = useTranslation();
  const { values, applied, set, drop } = state;
  // Asked here and not by the control: the drawer may be closed, and what is gone is dropped all the same.
  const databaseOptions = useDatabaseFilter(applied.databaseId, () => drop({ databaseId: null }));
  return (
    <>
      <Group>
        <SegmentedControl
          size="xs"
          aria-label={t("owners.questions.which")}
          value={values.state}
          onChange={(value) => set({ state: OWNER_QUESTION_STATES.find((s) => s === value) ?? "OPEN" })}
          data={[
            { value: "OPEN", label: t("owners.questions.open") },
            { value: "KEPT", label: t("owners.questions.kept") },
          ]}
        />
      </Group>
      <FilterPanel activeFilterCount={state.activeCount} storageKey={SETTINGS_KEY} link={state.link}>
        <Select
          label={t("owners.questions.database")}
          placeholder={t("common.state.any")}
          data={databaseOptions}
          value={values.databaseId === null ? null : String(values.databaseId)}
          onChange={(value) => set({ databaseId: value === null ? null : Number(value) })}
          searchable
          clearable
        />
      </FilterPanel>
    </>
  );
}

/** What a list without a row says. Where Toadie is not read there is no question to have, and that is what it says. */
function NoRows({ state, filtered, read }: { state: OwnerQuestionState; filtered: boolean; read: boolean | undefined }) {
  const { t } = useTranslation();
  if (read === false) {
    return <EmptyState icon={IconUserQuestion} label={t("owners.questions.notRead")} hint={t("owners.questions.notReadHint")} />;
  }
  const said = {
    OPEN: { none: t("owners.questions.empty"), matching: t("owners.questions.noMatches"), hint: t("owners.questions.emptyHint") },
    KEPT: { none: t("owners.questions.noKept"), matching: t("owners.questions.noKeptMatches"), hint: t("owners.questions.noKeptHint") },
  }[state];
  return <EmptyState icon={IconUserQuestion} label={filtered ? said.matching : said.none} hint={said.hint} />;
}

/** Who kept the owner set by hand, and when. */
function KeptBy({ question }: { question: OwnerQuestion | null }) {
  if (question?.state !== "KEPT") return null;
  return (
    <Table.Td style={WRAP}>
      {question.keptByName && <Text size="sm">{question.keptByName}</Text>}
      {question.keptAt !== null && <TimeAgo at={question.keptAt} size="xs" />}
    </Table.Td>
  );
}

function QuestionRow({
  row,
  selected,
  disabled,
  onToggle,
}: {
  row: Question;
  selected: boolean;
  disabled: boolean;
  onToggle: (on: boolean) => void;
}) {
  const { t } = useTranslation();
  return (
    <Table.Tr data-row={keyOf(row)} bg={selected ? "var(--mantine-color-default-hover)" : undefined}>
      <Table.Td>
        <Checkbox
          aria-label={t("assets.select.row", { name: row.path })}
          checked={selected}
          disabled={disabled}
          onChange={(event) => onToggle(event.currentTarget.checked)}
        />
      </Table.Td>
      <Table.Td style={WRAP}>
        <AssetName asset={row} />
        <Text size="xs" c="dimmed">
          {t(`catalog.kind.${row.kind}`)} · <MarkedName text={row.path} />
        </Text>
      </Table.Td>
      <Table.Td style={WRAP}>
        <Text size="sm">{row.owner.name}</Text>
      </Table.Td>
      <Table.Td style={WRAP}>
        <Text size="sm">{row.toadieOwner.owner.name}</Text>
        <Text size="xs" c="dimmed">
          {t("owners.questions.team", { team: toadieTeamText(row.toadieOwner.team) })}
        </Text>
      </Table.Td>
      <KeptBy question={row.ownerQuestion} />
    </Table.Tr>
  );
}

/**
 * The assets whose owner set by hand is not the one a team of Toadie gives them, and those where a person has kept the hand-set one
 * (`.claude/docs/catalog-model.md` "Owners to decide"). Anybody who is signed in answers, for several rows on screen at once.
 */
export default function OwnerQuestions() {
  const { t } = useTranslation();
  const read = useToadieRead();
  const filterState = useViewFilters(SETTINGS_KEY, OWNER_QUESTION_FIELDS);
  const { applied } = filterState;
  const params = filterState.params<OwnerQuestionParams>();
  // The list takes no sort; the order is the server's.
  const { page, setPage, pageSize, setPageSize } = usePagedSort<"path">("path", [JSON.stringify(params)], {
    key: SETTINGS_KEY,
    sortFields: ["path"],
  });
  const { data, isLoading, isError, error, isPlaceholderData, refetch } = useQuery({
    queryKey: [...OWNER_QUESTIONS_KEY, params, page, pageSize],
    queryFn: () => listOwnerQuestions({ ...params, page, pageSize }),
    // The rows of before stay while the next ones come, but never those of the other list under this one's name.
    placeholderData: (previous, query) =>
      (query?.queryKey[OWNER_QUESTIONS_KEY.length] as OwnerQuestionParams | undefined)?.state === params.state ? previous : undefined,
  });
  useLastPageFallback(data, { page, pageSize, setPage });
  const items = (data?.items ?? []).filter(isQuestion);
  // Rows of before stay on screen while the next ones come: they are not this question's answer.
  const fresh = data !== undefined && !isPlaceholderData;
  const selection = useResultsSelection(JSON.stringify([params, page, pageSize]), fresh ? items.map(keyOf) : null);
  const askedWithFilter = useAskedWithFilter(applied.databaseId !== null, isPlaceholderData);
  const bulk = useOwnerQuestionsBulk();

  const list = useRef<HTMLDivElement>(null);
  const rows = useRowFocus(list);
  useFocusAfterRowLeft(rows, bulk.running);
  const keepFocus = useFocusAfterRemoval(list, bulk.running);

  const picked = items.filter((row) => selection.keys.has(keyOf(row))).map(chosenOf);
  const unpickable = !fresh || bulk.running;
  /** As a run starts: what it gives back is told what the run is done with, and finds the rows as they were. */
  const startRun = () => {
    const was = rows.order();
    return (gone: (key: string) => boolean) => {
      // At once, and not only when the list no longer has them: reading it again may fail.
      selection.untick(gone);
      // With nothing left chosen the bar goes, and the button that was pressed with it.
      if (focusIsLost() || picked.every((row) => gone(row.key))) rows.focusFrom(was, was.find(gone) ?? was[0] ?? "", was.filter(gone));
    };
  };
  const toList = () => {
    const order = rows.order();
    rows.focusFrom(order, order[0] ?? "");
  };

  const title = t("owners.questions.title");
  const kept = applied.state === "KEPT";

  let body = null;
  // A page past the end has rows elsewhere: it is on its way to them, and says nothing of there being none.
  if ((isLoading && !data) || (items.length === 0 && (data?.total ?? 0) > 0)) body = <LoadingBlock />;
  else if (items.length > 0) {
    body = (
      <Table.ScrollContainer minWidth={kept ? 850 : 700}>
        <DataTable label={title}>
          <Table.Thead>
            <Table.Tr>
              <Table.Th style={{ width: 1 }}>
                <Checkbox
                  aria-label={t("assets.select.page")}
                  checked={picked.length === items.length}
                  indeterminate={picked.length > 0 && picked.length < items.length}
                  disabled={unpickable}
                  onChange={(event) => selection.tick(items.map(keyOf), event.currentTarget.checked)}
                />
              </Table.Th>
              <Table.Th>{t("owners.questions.column.asset")}</Table.Th>
              <Table.Th>{t("owners.questions.column.hand")}</Table.Th>
              <Table.Th>{t("owners.questions.column.toadie")}</Table.Th>
              {kept && <Table.Th>{t("owners.questions.column.keptBy")}</Table.Th>}
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {items.map((row) => (
              <QuestionRow
                key={keyOf(row)}
                row={row}
                selected={selection.keys.has(keyOf(row))}
                disabled={unpickable}
                onToggle={(on) => selection.tick([keyOf(row)], on)}
              />
            ))}
          </Table.Tbody>
        </DataTable>
      </Table.ScrollContainer>
    );
  } else if (!isError) body = <NoRows state={applied.state} filtered={askedWithFilter} read={read} />;

  return (
    <Stack gap="md">
      <PageHeader title={title} description={t("owners.questions.description")} />
      <QuestionFilters state={filterState} />
      {isError && (
        <Alert color="red" variant="light" title={t("owners.questions.loadFailed")}>
          <Stack gap="xs" align="flex-start">
            {loadErrorMessage(error, t)}
            <Button
              size="compact-xs"
              variant="default"
              onClick={() => {
                keepFocus();
                void refetch();
              }}
            >
              {t("lineage.paths.retry")}
            </Button>
          </Stack>
        </Alert>
      )}
      <OwnerQuestionsBulkBar
        picked={picked}
        bulk={bulk}
        offerKeep={!kept}
        onClear={selection.clear}
        keepFocus={keepFocus}
        toList={toList}
        onRun={startRun}
      />
      <Box ref={list} tabIndex={-1} role="group" aria-label={title} aria-busy={isPlaceholderData || undefined} onFocus={rows.onFocus}>
        {body}
      </Box>
      <PaginationBar total={data?.total ?? 0} page={page} pageSize={pageSize} onPageChange={setPage} onPageSizeChange={setPageSize} />
    </Stack>
  );
}
