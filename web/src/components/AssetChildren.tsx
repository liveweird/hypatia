import { useState } from "react";
import { Alert, Group, Paper, Stack, Text, Title } from "@mantine/core";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { listAssets, type Asset, type AssetKind } from "../api/assets";
import { useLastPageFallback } from "../hooks/usePagedSort";
import { loadErrorMessage } from "../utils/saveError";
import AssetName from "./AssetName";
import AssetsTable from "./AssetsTable";
import PaginationBar from "./PaginationBar";

const CHILD_KIND: Partial<Record<AssetKind, AssetKind>> = { DATABASE: "SCHEMA", SCHEMA: "TABLE", TABLE: "COLUMN" };

/**
 * What an asset contains: a table's columns in the same table the Columns page uses, a schema's tables the same way, and
 * a database's schemas as a plain list. Paged, because a schema can hold thousands of tables. The list of an asset that is
 * gone from its database asks for the removed children (the server answers the active ones by default); each row then
 * reads gray with its "gone from the database" badge, as everywhere else (`AssetName`).
 */
export default function AssetChildren({ asset }: { asset: Asset }) {
  const { t } = useTranslation();
  const kind = CHILD_KIND[asset.kind];
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(60);
  const removed = asset.state === "REMOVED";
  const { data, isLoading, isError, error } = useQuery({
    queryKey: ["assets", "children", "page", asset.id, removed, page, pageSize],
    queryFn: () =>
      listAssets({
        page,
        pageSize,
        kind: kind ?? "COLUMN",
        parentId: asset.id,
        state: removed ? "REMOVED" : undefined,
        sort: kind === "COLUMN" ? "position" : "name",
      }),
    placeholderData: keepPreviousData,
    enabled: kind !== undefined,
  });
  useLastPageFallback(data, { page, pageSize, setPage });
  if (!kind) return null;
  const title =
    kind === "COLUMN" ? t("assets.columns.title") : kind === "TABLE" ? t("assets.tables.title") : t("assets.page.schemas");

  return (
    <Paper withBorder radius="md" p="md">
      <Stack gap="sm">
        <Title order={3} size="h4">
          {title}
        </Title>
        {isError && (
          <Alert color="red" variant="light" title={t("assets.loadFailed")}>
            {loadErrorMessage(error, t)}
          </Alert>
        )}
        {kind === "SCHEMA" ? (
          <Stack gap={4} aria-label={title} role="list">
            {(data?.items ?? []).map((schema) => (
              <Group key={schema.id} gap="sm" role="listitem">
                <AssetName asset={schema} />
                <Text size="xs" c="dimmed">
                  {t("assets.explorer.tables", { count: schema.childCount })}
                </Text>
              </Group>
            ))}
            {data?.items.length === 0 && (
              <Text size="sm" c="dimmed">
                {t("assets.page.noChildren")}
              </Text>
            )}
          </Stack>
        ) : kind === "TABLE" || kind === "COLUMN" ? (
          <AssetsTable
            kind={kind}
            label={title}
            rows={data?.items}
            isLoading={isLoading && !data}
            isError={isError}
            emptyLabel={t(kind === "COLUMN" ? "assets.page.noColumns" : "assets.page.noChildren")}
            showPlace={false}
          />
        ) : null}
        <PaginationBar
          total={data?.total ?? 0}
          page={page}
          pageSize={pageSize}
          onPageChange={setPage}
          onPageSizeChange={(size) => {
            setPageSize(size);
            setPage(1);
          }}
        />
      </Stack>
    </Paper>
  );
}
