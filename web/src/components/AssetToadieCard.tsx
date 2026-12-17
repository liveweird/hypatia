import { useState } from "react";
import { Alert, Anchor, Button, Group, Menu, Paper, Stack, Text, Title } from "@mantine/core";
import { IconPlus, IconTrash } from "@tabler/icons-react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { Asset } from "../api/assets";
import {
  TOADIE_REFERENCE_KINDS,
  deleteToadieReference,
  getToadie,
  listToadieReferences,
  type ToadieReference,
  type ToadieReferenceKind,
} from "../api/toadie";
import { useDeleteConfirm } from "../hooks/useDeleteConfirm";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { TOADIE_PHRASES } from "../utils/toadieKinds";
import { toadieEntityUrl } from "../utils/toadieLinks";
import ConfirmDeleteModal from "./ConfirmDeleteModal";
import LoadingBlock from "./LoadingBlock";
import RowActionsMenu from "./RowActionsMenu";
import ToadieReferenceFormModal from "./ToadieReferenceFormModal";

const GROUP_LABELS: Record<ToadieReferenceKind, ParseKeys> = { SAME: "assets.toadie.group.SAME", USED_BY: "assets.toadie.group.USED_BY" };
const WRAP = { overflowWrap: "anywhere" } as const;

/**
 * What is said about an asset and the entities of Toadie: "same as" and "used by", its own and what is said above it (each with the
 * asset it is said on), every one a link that opens the entity in Toadie in a new tab. Only drawn where the deployment gives the
 * address of Toadie; the references exist whether or not it does. A column has none of its own and shows those above it.
 */
export default function AssetToadieCard({ asset }: { asset: Asset }) {
  const settings = useQuery({ queryKey: ["toadie"], queryFn: getToadie, staleTime: Infinity });
  const address = settings.data?.browserUrl;
  return address ? <ToadieCard asset={asset} address={address} /> : null;
}

function ToadieCard({ asset, address }: { asset: Asset; address: string }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const references = useQuery({ queryKey: ["assets", "toadie", asset.id], queryFn: () => listToadieReferences(asset.id) });
  const [adding, setAdding] = useState(false);
  const remove = useDeleteConfirm<ToadieReference>({
    mutationFn: (reference) => deleteToadieReference(reference.id),
    successMessage: t("assets.toadie.deleted"),
    onSuccess: async () => {
      await queryClient.invalidateQueries({ queryKey: ["assets"] });
    },
  });

  const items = references.data?.items ?? [];
  const groups = TOADIE_REFERENCE_KINDS.map((kind) => ({ kind, rows: items.filter((reference) => reference.kind === kind) })).filter(
    (group) => group.rows.length > 0,
  );
  const column = asset.kind === "COLUMN";
  // The server refuses a reference on an asset that its database no longer has, as it does a link.
  const canAdd = !column && asset.state === "ACTIVE";

  return (
    <Paper withBorder radius="md" p="md">
      <Stack gap="sm">
        <Group justify="space-between">
          <Title order={3} size="h4">
            {t("assets.toadie.title")}
          </Title>
          {canAdd && (
            <Button size="xs" variant="default" leftSection={<IconPlus size={14} />} onClick={() => setAdding(true)}>
              {t("assets.toadie.add")}
            </Button>
          )}
        </Group>
        {column && (
          <Text size="sm" c="dimmed">
            {t("assets.toadie.columnHint")}
          </Text>
        )}

        {references.isPending ? (
          <LoadingBlock py="sm" />
        ) : references.isError ? (
          <Alert color="red" variant="light" title={t("assets.toadie.loadFailed")}>
            {loadErrorMessage(references.error, t)}
          </Alert>
        ) : groups.length === 0 ? (
          <Text size="sm" c="dimmed">
            {t(column ? "assets.toadie.noneBelow" : "assets.toadie.none")}
          </Text>
        ) : (
          groups.map(({ kind, rows }) => (
            <Stack key={kind} gap={4}>
              <Text size="sm" fw={600}>
                {t(GROUP_LABELS[kind])}
              </Text>
              {rows.map((reference) => (
                <ReferenceRow key={reference.id} reference={reference} address={address} onDelete={() => remove.requestDelete(reference)} />
              ))}
            </Stack>
          ))
        )}
      </Stack>

      <ToadieReferenceFormModal asset={asset} address={address} opened={adding} onClose={() => setAdding(false)} />
      <ConfirmDeleteModal
        confirm={remove}
        title={t("assets.toadie.deleteTitle")}
        errorTitle={t("assets.toadie.deleteFailed")}
        errorMessage={(error) =>
          saveErrorMessage(error, t, {
            notFound: "assets.toadie.gone",
            failedStatus: "common.error.actionFailedStatus",
            failed: "common.error.actionFailed",
          })
        }
        body={(reference) =>
          t("assets.toadie.deleteBody", {
            relation: t(TOADIE_PHRASES[reference.kind]),
            entity: `${reference.blueprint} / ${reference.identifier}`,
          })
        }
      />
    </Paper>
  );
}

function ReferenceRow({ reference, address, onDelete }: { reference: ToadieReference; address: string; onDelete: () => void }) {
  const { t } = useTranslation();
  const entity = `${reference.blueprint} / ${reference.identifier}`;
  return (
    <Group justify="space-between" align="flex-start" wrap="nowrap" gap="sm">
      <Stack gap={2} style={{ minWidth: 0 }}>
        <Anchor
          href={toadieEntityUrl(address, reference.blueprint, reference.identifier)}
          target="_blank"
          rel="noopener noreferrer"
          size="sm"
          fw={500}
          style={WRAP}
          aria-label={t("assets.toadie.open", { entity, relation: t(GROUP_LABELS[reference.kind]) })}
        >
          {entity}
        </Anchor>
        {reference.inherited && (
          <Text size="sm" c="dimmed" style={WRAP}>
            {t("assets.toadie.saidOn")}{" "}
            <Anchor component={RouterLink} to={`/assets/${reference.asset.id}`} size="sm">
              {reference.asset.name}
            </Anchor>
          </Text>
        )}
        {reference.createdByName && (
          <Text size="sm" c="dimmed" style={WRAP}>
            {t("assets.toadie.saidBy", { name: reference.createdByName })}
          </Text>
        )}
        {reference.note && (
          <Text size="sm" c="dimmed" style={{ whiteSpace: "pre-wrap", ...WRAP }}>
            {reference.note}
          </Text>
        )}
      </Stack>
      {/* What is said above is changed where it is said: the row links there. */}
      {!reference.inherited && (
        <RowActionsMenu label={t("common.table.operationsAria", { name: `${entity} (${t(GROUP_LABELS[reference.kind])})` })}>
          <Menu.Item color="red" leftSection={<IconTrash size={14} />} onClick={onDelete}>
            {t("common.action.delete")}
          </Menu.Item>
        </RowActionsMenu>
      )}
    </Group>
  );
}
