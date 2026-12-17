import type { ReactNode } from "react";
import { Link as RouterLink } from "react-router-dom";
import { Alert, Anchor, Button, Group, Paper, Progress, SimpleGrid, Stack, Table, Text, Title } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import { IconChecklist, IconDatabasePlus } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { getOverview, type Overview } from "../api/graph";
import { isAdmin } from "../api/session";
import ClassificationBadges from "../components/ClassificationBadges";
import DataTable from "../components/DataTable";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import SyncRunBadge from "../components/SyncRunBadge";
import TimeAgo from "../components/TimeAgo";
import { clearFilters, presetClassification, presetNoOwner } from "../hooks/useAssetFilters";
import { usePendingSuggestionCount } from "../hooks/usePendingSuggestionCount";
import { showWaitingSuggestions } from "../hooks/useSuggestionFilters";
import { loadErrorMessage } from "../utils/saveError";

// Tables, columns and duplicates keep their filters in stored per-view state, so a tile that shows a total forgets them
// (`clearsFilters` names the list) and leads to the whole list.
function Tile({ label, value, to, clearsFilters }: { label: string; value: number; to?: string; clearsFilters?: string }) {
  const { i18n } = useTranslation();
  return (
    <Paper withBorder p="md" radius="md">
      <Text size="sm" c="dimmed">
        {to ? (
          <Anchor
            component={RouterLink}
            to={to}
            c="dimmed"
            size="sm"
            onClick={clearsFilters ? () => clearFilters(clearsFilters) : undefined}
          >
            {label}
          </Anchor>
        ) : (
          label
        )}
      </Text>
      <Text fz={28} fw={600} lh={1.2}>
        {value.toLocaleString(i18n.language)}
      </Text>
    </Paper>
  );
}

function Share({ label, done, total }: { label: string; done: number; total: number }) {
  const { t, i18n } = useTranslation();
  const percent = total === 0 ? 0 : Math.floor((done / total) * 100);
  return (
    <Stack gap={4}>
      <Group justify="space-between" wrap="nowrap" gap="sm">
        <Text size="sm">{label}</Text>
        <Text size="sm" c="dimmed">
          {t("home.share", { done: done.toLocaleString(i18n.language), total: total.toLocaleString(i18n.language), percent })}
        </Text>
      </Group>
      <Progress value={percent} size="sm" color="teal" aria-label={label} />
    </Stack>
  );
}

function Section({ title, children }: { title: string; children: ReactNode }) {
  return (
    <Stack gap="xs">
      <Title order={3} size="h4">{title}</Title>
      {children}
    </Stack>
  );
}

/**
 * One slim line above the overview while suggestions wait: what it is, and the way to them. Nothing at zero, and nothing when the
 * count is unknown. A note and not a live region: the count is refetched every minute, and a screen reader must not read it out each time.
 */
function SuggestionsBanner() {
  const { t, i18n } = useTranslation();
  const count = usePendingSuggestionCount();
  if (count === 0) return null;
  return (
    <Alert color="orange" variant="light" icon={<IconChecklist size={18} />} role="note" py="xs">
      <Group gap="sm">
        <Text size="sm">{t("home.suggestions.banner", { count, formatted: count.toLocaleString(i18n.language) })}</Text>
        <Anchor component={RouterLink} to="/suggestions" size="sm" fw={600} onClick={showWaitingSuggestions}>
          {t("home.suggestions.review")}
        </Anchor>
      </Group>
    </Alert>
  );
}

export default function Home() {
  const { t } = useTranslation();
  const admin = isAdmin();
  const { data, isLoading, isError, error } = useQuery({ queryKey: ["overview"], queryFn: getOverview });

  return (
    <Stack gap="md">
      <PageHeader title={t("home.title")} description={t("home.subtitle")} />
      <SuggestionsBanner />
      {isError && (
        <Alert color="red" variant="light" title={t("home.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}
      {isLoading && <LoadingBlock />}
      {data &&
        (data.databases === 0 ? (
          <Paper withBorder p="xl" radius="md">
            <Stack gap="sm" align="flex-start">
              <Title order={3} size="h4">{t("home.empty.title")}</Title>
              <Text size="sm" maw={560}>
                {t(admin ? "home.empty.admin" : "home.empty.other")}
              </Text>
              {admin && (
                <Button
                  component={RouterLink}
                  to="/databases"
                  state={{ openCreate: true }}
                  leftSection={<IconDatabasePlus size={16} />}
                >
                  {t("home.empty.action")}
                </Button>
              )}
            </Stack>
          </Paper>
        ) : (
          <OverviewBody data={data} />
        ))}
    </Stack>
  );
}

/** How many tables or columns a classification covers, leading to the list of them. */
function UsageLink({ list, usage }: { list: "tables" | "columns"; usage: Overview["classifications"][number] }) {
  const { i18n } = useTranslation();
  return (
    <Anchor
      component={RouterLink}
      to={`/${list}`}
      size="sm"
      onClick={() => presetClassification(list, usage.classification.key)}
    >
      {usage[list].toLocaleString(i18n.language)}
    </Anchor>
  );
}

function OverviewBody({ data }: { data: Overview }) {
  const { t, i18n } = useTranslation();
  const used = data.classifications.filter((usage) => usage.tables + usage.columns > 0);
  return (
    <Stack gap="lg">
      <SimpleGrid cols={{ base: 2, sm: 3, lg: 6 }}>
        <Tile label={t("home.tile.databases")} value={data.databases} to="/databases" />
        <Tile label={t("home.tile.schemas")} value={data.counts.schemas} to="/explorer" />
        <Tile label={t("home.tile.tables")} value={data.counts.tables} to="/tables" clearsFilters="tables" />
        <Tile label={t("home.tile.columns")} value={data.counts.columns} to="/columns" clearsFilters="columns" />
        <Tile label={t("home.tile.references")} value={data.references} to="/graph" />
        <Tile label={t("home.tile.duplicates")} value={data.duplicates} to="/duplicates" clearsFilters="duplicates" />
      </SimpleGrid>

      <Section title={t("home.progress.title")}>
        <Paper withBorder p="md" radius="md">
          <Stack gap="sm">
            <Share label={t("home.progress.describedTables")} done={data.describedTables} total={data.counts.tables} />
            <Share label={t("home.progress.ownedTables")} done={data.ownedTables} total={data.counts.tables} />
            <Share label={t("home.progress.describedColumns")} done={data.describedColumns} total={data.counts.columns} />
            <Share label={t("home.progress.classifiedColumns")} done={data.classifiedColumns} total={data.counts.columns} />
            <Share label={t("home.progress.originColumns")} done={data.columnsWithOrigin} total={data.counts.columns} />
          </Stack>
        </Paper>
        {data.ownedTables < data.counts.tables && (
          <Anchor component={RouterLink} to="/tables" size="sm" onClick={() => presetNoOwner("tables")}>
            {t("home.progress.withoutOwner", { formatted: (data.counts.tables - data.ownedTables).toLocaleString(i18n.language) })}
          </Anchor>
        )}
        {data.removed > 0 && (
          <Text size="sm" c="dimmed">
            {t("home.removed", { count: data.removed, total: data.removed.toLocaleString(i18n.language) })}
          </Text>
        )}
      </Section>

      <SimpleGrid cols={{ base: 1, md: 2 }} spacing="lg">
        <Section title={t("home.classifications.title")}>
          {used.length === 0 ? (
            <Text size="sm" c="dimmed">
              {t("home.classifications.none")}
            </Text>
          ) : (
            <Table.ScrollContainer minWidth={320}>
              <DataTable label={t("home.classifications.title")}>
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>{t("home.classifications.name")}</Table.Th>
                    <Table.Th ta="right">{t("home.classifications.tables")}</Table.Th>
                    <Table.Th ta="right">{t("home.classifications.columns")}</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {used.map((usage) => (
                    <Table.Tr key={usage.classification.id}>
                      <Table.Td>
                        <ClassificationBadges own={[usage.classification]} />
                      </Table.Td>
                      <Table.Td ta="right">
                        <UsageLink list="tables" usage={usage} />
                      </Table.Td>
                      <Table.Td ta="right">
                        <UsageLink list="columns" usage={usage} />
                      </Table.Td>
                    </Table.Tr>
                  ))}
                </Table.Tbody>
              </DataTable>
            </Table.ScrollContainer>
          )}
        </Section>

        <Section title={t("home.recent.title")}>
          {data.recentSyncs.length === 0 ? (
            <Text size="sm" c="dimmed">
              {t("home.recent.none")}
            </Text>
          ) : (
            <Table.ScrollContainer minWidth={320}>
              <DataTable label={t("home.recent.title")}>
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>{t("home.recent.database")}</Table.Th>
                    <Table.Th>{t("home.recent.when")}</Table.Th>
                    <Table.Th>{t("home.recent.outcome")}</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {data.recentSyncs.map(({ databaseName, run }) => (
                    <Table.Tr key={run.id}>
                      <Table.Td>
                        <Anchor component={RouterLink} to={`/databases/${run.databaseId}`} size="sm" fw={500}>
                          {databaseName}
                        </Anchor>
                      </Table.Td>
                      <Table.Td>
                        <TimeAgo at={run.startedAt} />
                      </Table.Td>
                      <Table.Td>
                        <SyncRunBadge run={run} />
                      </Table.Td>
                    </Table.Tr>
                  ))}
                </Table.Tbody>
              </DataTable>
            </Table.ScrollContainer>
          )}
        </Section>
      </SimpleGrid>
    </Stack>
  );
}
