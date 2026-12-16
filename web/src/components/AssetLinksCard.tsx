import { useState } from "react";
import { Alert, Anchor, Badge, Button, Group, Menu, Paper, Stack, Text, Title } from "@mantine/core";
import { IconPencil, IconPlus, IconTrash } from "@tabler/icons-react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { deleteLink, listAssetLinks, type Asset, type Link } from "../api/assets";
import { useDeleteConfirm } from "../hooks/useDeleteConfirm";
import { LINK_RELATIONS, RELATION_LABELS, relationOf, startsAt } from "../utils/assetLinks";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import ConfirmDeleteModal from "./ConfirmDeleteModal";
import LinkFormModal from "./LinkFormModal";
import LoadingBlock from "./LoadingBlock";
import RowActionsMenu from "./RowActionsMenu";

/**
 * The links of a table or column, grouped by how they read from its side: what it references, what references it, what
 * it derives from, what it feeds and its duplicates. Links read from the database are shown but cannot be changed.
 */
export default function AssetLinksCard({ asset }: { asset: Asset }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const links = useQuery({ queryKey: ["assets", "links", asset.id], queryFn: () => listAssetLinks(asset.id) });
  const [form, setForm] = useState<{ link: Link | null } | null>(null);
  const remove = useDeleteConfirm<Link>({
    mutationFn: (link) => deleteLink(link.id),
    successMessage: t("assets.links.deleted"),
    onSuccess: async () => {
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["assets"] }),
        queryClient.invalidateQueries({ queryKey: ["graph"] }),
        queryClient.invalidateQueries({ queryKey: ["overview"] }),
      ]);
    },
  });

  const items = links.data?.items ?? [];
  const groups = LINK_RELATIONS.map((relation) => ({
    relation,
    links: items.filter((link) => relationOf(link.kind, startsAt(link, asset)) === relation),
  })).filter((group) => group.links.length > 0);

  return (
    <Paper withBorder radius="md" p="md">
      <Stack gap="sm">
        <Group justify="space-between">
          <Title order={3} size="h4">
            {t("assets.links.title")}
          </Title>
          <Button size="xs" variant="default" leftSection={<IconPlus size={14} />} onClick={() => setForm({ link: null })}>
            {t("assets.links.add")}
          </Button>
        </Group>

        {links.isPending ? (
          <LoadingBlock py="sm" />
        ) : links.isError ? (
          <Alert color="red" variant="light" title={t("assets.links.loadFailed")}>
            {loadErrorMessage(links.error, t)}
          </Alert>
        ) : groups.length === 0 ? (
          <Text size="sm" c="dimmed">
            {t("assets.links.none")}
          </Text>
        ) : (
          groups.map(({ relation, links: group }) => (
            <Stack key={relation} gap={4}>
              <Text size="sm" fw={600}>
                {t(RELATION_LABELS[relation])}
              </Text>
              {group.map((link) => (
                <LinkRow
                  key={link.id}
                  link={link}
                  asset={asset}
                  onEdit={() => setForm({ link })}
                  onDelete={() => remove.requestDelete(link)}
                />
              ))}
            </Stack>
          ))
        )}
        {items.some((link) => link.provenance === "DATABASE") && (
          <Text size="xs" c="dimmed">
            {t("assets.links.readOnly")}
          </Text>
        )}
        {links.data?.truncated && (
          <Alert color="orange" variant="light">
            {t("assets.links.truncated")}
          </Alert>
        )}
      </Stack>

      <LinkFormModal
        asset={asset}
        link={form?.link ?? null}
        opened={form !== null}
        onClose={() => setForm(null)}
      />
      <ConfirmDeleteModal
        confirm={remove}
        title={t("assets.links.deleteTitle")}
        errorTitle={t("assets.links.deleteFailed")}
        errorMessage={(error) =>
          saveErrorMessage(error, t, {
            conflict: "assets.links.conflict",
            notFound: "assets.links.gone",
            failedStatus: "common.error.actionFailedStatus",
            failed: "common.error.actionFailed",
          })
        }
        body={(link) => t("assets.links.deleteBody", { source: link.source.path, target: link.target.path })}
      />
    </Paper>
  );
}

function LinkRow({
  link,
  asset,
  onEdit,
  onDelete,
}: {
  link: Link;
  asset: Asset;
  onEdit: () => void;
  onDelete: () => void;
}) {
  const { t } = useTranslation();
  const outgoing = startsAt(link, asset);
  const own = outgoing ? link.source : link.target;
  const other = outgoing ? link.target : link.source;
  const imported = link.provenance === "DATABASE";
  const gone = other.state === "REMOVED";
  return (
    <Group justify="space-between" align="flex-start" wrap="nowrap" gap="sm">
      <Stack gap={2} style={{ minWidth: 0 }}>
        <Group gap={6} wrap="wrap">
          {own.id !== asset.id && (
            <Text size="sm" c="dimmed">
              {own.name} {outgoing ? "→" : "←"}
            </Text>
          )}
          <Anchor component={RouterLink} to={`/assets/${other.id}`} size="sm" fw={500} c={gone ? "dimmed" : undefined} style={{ overflowWrap: "anywhere" }}>
            {other.path}
          </Anchor>
          {gone && (
            <Badge size="xs" color="gray" variant="light" tt="none">
              {t("catalog.state.REMOVED")}
            </Badge>
          )}
          <Badge size="xs" color="gray" variant="outline" tt="none">
            {t(`catalog.provenance.${link.provenance}`)}
          </Badge>
          {link.transformation && (
            <Badge size="xs" color="gray" variant="light" tt="none">
              {t(`catalog.transformation.${link.transformation}`)}
            </Badge>
          )}
        </Group>
        {link.note && (
          <Text size="sm" c="dimmed" style={{ whiteSpace: "pre-wrap" }}>
            {link.note}
          </Text>
        )}
        {link.constraintName && (
          <Text size="xs" c="dimmed">
            {t("assets.links.constraint", { name: link.constraintName })}
          </Text>
        )}
      </Stack>
      {!imported && (
        <RowActionsMenu label={t("common.table.operationsAria", { name: other.path })}>
          <Menu.Item leftSection={<IconPencil size={14} />} onClick={onEdit}>
            {t("common.action.edit")}
          </Menu.Item>
          <Menu.Item color="red" leftSection={<IconTrash size={14} />} onClick={onDelete}>
            {t("common.action.delete")}
          </Menu.Item>
        </RowActionsMenu>
      )}
    </Group>
  );
}
