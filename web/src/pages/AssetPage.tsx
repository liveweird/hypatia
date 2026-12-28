import { Alert, Badge, Button, Group, Paper, Stack, Title } from "@mantine/core";
import { IconArrowsSplit2, IconBinaryTree2, IconRoute } from "@tabler/icons-react";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link as RouterLink, useParams } from "react-router-dom";
import { getAsset } from "../api/assets";
import { ApiError } from "../api/http";
import AssetBreadcrumb from "../components/AssetBreadcrumb";
import AssetChildren from "../components/AssetChildren";
import AssetDuplicateCandidates from "../components/AssetDuplicateCandidates";
import AssetFacts from "../components/AssetFacts";
import AssetHistory from "../components/AssetHistory";
import AssetIcon from "../components/AssetIcon";
import AssetKeys from "../components/AssetKeys";
import AssetLineageChecksCards from "../components/AssetLineageChecksCards";
import AssetLinksCard from "../components/AssetLinksCard";
import AssetMetadataCard from "../components/AssetMetadataCard";
import AssetSuggestionsBelow from "../components/AssetSuggestionsBelow";
import AssetSuggestionsCard from "../components/AssetSuggestionsCard";
import AssetToadieCard from "../components/AssetToadieCard";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import { loadErrorMessage } from "../utils/saveError";
import { pathsFromLink } from "../utils/viewLinks";

export default function AssetPage() {
  const id = Number(useParams().id);
  // Keyed by id so the edit form and the open dialogs of one asset never carry over to the next.
  return <AssetView key={id} id={id} />;
}

function AssetView({ id }: { id: number }) {
  const { t } = useTranslation();
  const valid = Number.isInteger(id) && id >= 0;
  const detail = useQuery({ queryKey: ["assets", "detail", id], queryFn: () => getAsset(id), enabled: valid });

  if (!valid || (detail.error instanceof ApiError && detail.error.status === 404)) {
    return (
      <Stack gap="md">
        <PageHeader title={t("assets.page.notFoundTitle")} backTo={{ to: "/explorer", label: t("assets.explorer.title") }} />
        <Alert color="red" variant="light">
          {t("assets.page.notFound")}
        </Alert>
      </Stack>
    );
  }
  if (detail.isError) {
    return (
      <Stack gap="md">
        <PageHeader title={t("assets.page.loadFailed")} />
        <Alert color="red" variant="light">
          {loadErrorMessage(detail.error, t)}
        </Alert>
      </Stack>
    );
  }
  if (!detail.data) return <LoadingBlock />;

  const { asset, keys } = detail.data;
  const linkable = asset.kind === "TABLE" || asset.kind === "COLUMN";
  // A column is shown in the lineage of its table, with its path lit.
  const lineageQuery = asset.kind === "COLUMN" ? `focusId=${asset.tableId}&columnId=${asset.id}` : `focusId=${asset.id}`;
  return (
    <Stack gap="md">
      <AssetBreadcrumb asset={asset} />
      <PageHeader
        title={asset.name}
        description={
          <Group gap="xs" component="span">
            <AssetIcon kind={asset.kind} tableType={asset.tableType} />
            {asset.tableType ? t(`catalog.tableType.${asset.tableType}`) : t(`catalog.kind.${asset.kind}`)}
            {asset.state === "REMOVED" && (
              <Badge size="sm" color="gray" variant="light" tt="none">
                {t("catalog.state.REMOVED")}
              </Badge>
            )}
          </Group>
        }
        actions={
          <>
            <Button
              component={RouterLink}
              to={`/graph?focusId=${asset.id}`}
              variant="default"
              leftSection={<IconBinaryTree2 size={16} />}
            >
              {t("assets.page.showInGraph")}
            </Button>
            {linkable && (
              <Button
                component={RouterLink}
                to={`/lineage?${lineageQuery}`}
                variant="default"
                leftSection={<IconArrowsSplit2 size={16} />}
              >
                {t("assets.page.showLineage")}
              </Button>
            )}
            {linkable && (
              <Button component={RouterLink} to={pathsFromLink(asset)} variant="default" leftSection={<IconRoute size={16} />}>
                {t("assets.page.showPaths")}
              </Button>
            )}
          </>
        }
      />
      <AssetFacts asset={asset} />
      <AssetMetadataCard asset={asset} />
      {/* What agents suggested is never part of the metadata above: it has a card of its own, and appears only while something waits. */}
      <AssetSuggestionsCard asset={asset} />
      {/* Also for a column that is gone from its database: what was decided about it is cleared here. */}
      {asset.kind === "COLUMN" && (
        <>
          <AssetLineageChecksCards column={asset} />
        </>
      )}
      {asset.kind !== "COLUMN" && <AssetSuggestionsBelow asset={asset} />}
      {(asset.kind === "TABLE" || asset.kind === "SCHEMA" || asset.kind === "DATABASE") && <AssetChildren asset={asset} />}
      {asset.kind === "TABLE" && <AssetKeys keys={keys} />}
      {linkable && <AssetLinksCard asset={asset} />}
      {asset.kind === "COLUMN" && <AssetDuplicateCandidates column={asset} />}
      <AssetToadieCard asset={asset} />
      <Paper withBorder radius="md" p="md">
        <Stack gap="sm">
          <Title order={3} size="h4">
            {t("assets.history.title")}
          </Title>
          <AssetHistory assetId={asset.id} />
        </Stack>
      </Paper>
    </Stack>
  );
}
