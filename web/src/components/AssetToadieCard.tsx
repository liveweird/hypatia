import { Fragment, useState } from "react";
import { Alert, Anchor, Button, Group, Menu, Paper, Stack, Text, Title } from "@mantine/core";
import { IconPlus, IconTrash } from "@tabler/icons-react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { Asset } from "../api/assets";
import { isAdmin } from "../api/session";
import {
  TOADIE_REFERENCE_KINDS,
  deleteToadieReference,
  listToadieReferences,
  type ToadieReference,
} from "../api/toadie";
import { useDeleteConfirm } from "../hooks/useDeleteConfirm";
import { useToadieAddress } from "../hooks/useToadieAddress";
import { busyDatabases, loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { toadieKeys, toadieLabel, toadieTeamText, toadieTitle } from "../utils/toadieEntity";
import { TOADIE_GROUP_LABELS, TOADIE_PHRASES } from "../utils/toadieKinds";
import { toadieEntityUrl } from "../utils/toadieLinks";
import { whyNoOwner, type NoOwnerReason } from "../utils/toadieOwnerNotes";
import ConfirmDeleteModal from "./ConfirmDeleteModal";
import LoadingBlock from "./LoadingBlock";
import MarkedName from "./MarkedName";
import RowActionsMenu from "./RowActionsMenu";
import ToadieReadingStatus from "./ToadieReadingStatus";
import ToadieReferenceFormModal from "./ToadieReferenceFormModal";
import ToadieStateNote from "./ToadieStateNote";
import ToadieUsers from "./ToadieUsers";

const WRAP = { overflowWrap: "anywhere" } as const;

/** A reason that is said in the row of one reference. */
type RowReason = Exclude<NoOwnerReason, { why: "different" }>;

/**
 * What is said about an asset and the entities of Toadie: "same as" and "used by", its own and what is said above it (each with the
 * asset it is said on), every one a link that opens the entity in Toadie in a new tab, unless the entity is no longer there.
 * Where the server reads Toadie each shows the title of its entity and what is wrong with it, and a "same as" who uses that
 * entity, and why no owner follows from it where none does. Only drawn where an administrator has set the
 * address of Toadie for links; the references exist whether or not it does. A column has none of its own and shows those above it.
 */
export default function AssetToadieCard({ asset }: { asset: Asset }) {
  const address = useToadieAddress();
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
  const noOwner = whyNoOwner(items);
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
                {t(TOADIE_GROUP_LABELS[kind])}
              </Text>
              {rows.map((reference) => {
                const reason = noOwner.get(reference.id);
                // Words about several references stand after their rows, not in one of them.
                const ofAll = reason?.why === "different";
                return (
                  <Fragment key={reference.id}>
                    <ReferenceRow
                      reference={reference}
                      address={address}
                      noOwner={ofAll ? undefined : reason}
                      onDelete={() => remove.requestDelete(reference)}
                    />
                    {ofAll && (
                      <Text size="sm" c="dimmed" mt="xs" style={WRAP}>
                        {t("assets.toadie.owner.different")}
                      </Text>
                    )}
                  </Fragment>
                );
              })}
            </Stack>
          ))
        )}
        <ToadieReadingStatus />
      </Stack>

      <ToadieReferenceFormModal asset={asset} address={address} opened={adding} onClose={() => setAdding(false)} />
      <ConfirmDeleteModal
        confirm={remove}
        title={t("assets.toadie.deleteTitle")}
        errorTitle={t("assets.toadie.deleteFailed")}
        errorMessage={(error) =>
          // Busy without a database is a reading of Toadie that is being published.
          busyDatabases(error)?.length === 0
            ? t("assets.toadie.readingBusyDelete")
            : saveErrorMessage(error, t, {
                notFound: "assets.toadie.gone",
                failedStatus: "common.error.actionFailedStatus",
                failed: "common.error.actionFailed",
              })
        }
        body={(reference) =>
          t("assets.toadie.deleteBody", {
            relation: t(TOADIE_PHRASES[reference.kind]),
            entity:
              reference.toadieState === "GONE" ? `${toadieLabel(reference)} (${t("assets.toadie.state.goneShort")})` : toadieLabel(reference),
          })
        }
      />
    </Paper>
  );
}

function ReferenceRow({
  reference,
  address,
  noOwner,
  onDelete,
}: {
  reference: ToadieReference;
  address: string;
  noOwner: RowReason | undefined;
  onDelete: () => void;
}) {
  const { t } = useTranslation();
  const label = toadieLabel(reference);
  const keys = toadieKeys(reference);
  const title = toadieTitle(reference);
  const name = title === null ? keys : <MarkedName text={title} />;
  const gone = reference.toadieState === "GONE";
  const { createdByName, byAgent } = reference;
  const saidBy = createdByName && byAgent ? t("assets.history.byAgent", { name: createdByName }) : createdByName;
  const group = t(TOADIE_GROUP_LABELS[reference.kind]);
  // A gone entity and a new one under its names can both be referred to: the state tells their menus apart.
  const menuName = `${label} (${gone ? `${group}, ${t("assets.toadie.state.goneShort")}` : group})`;
  return (
    <Group justify="space-between" align="flex-start" wrap="nowrap" gap="sm">
      <Stack gap={2} style={{ minWidth: 0 }}>
        {gone ? (
          <Text size="sm" fw={500} style={WRAP}>
            {name}
          </Text>
        ) : (
          <Anchor
            href={toadieEntityUrl(address, reference.blueprint, reference.identifier)}
            target="_blank"
            rel="noopener noreferrer"
            size="sm"
            fw={500}
            style={WRAP}
            aria-label={t("assets.toadie.open", { entity: label, relation: group })}
          >
            {name}
          </Anchor>
        )}
        {title !== null && (
          <Text size="sm" c="dimmed" style={WRAP}>
            {keys}
          </Text>
        )}
        <ToadieStateNote state={reference.toadieState} goneSince={reference.goneSince} />
        {noOwner && <NoOwnerNote reason={noOwner} />}
        {reference.inherited && (
          <Text size="sm" c="dimmed" style={WRAP}>
            {t("assets.toadie.saidOn")}{" "}
            <Anchor component={RouterLink} to={`/assets/${reference.asset.id}`} size="sm">
              {reference.asset.name}
            </Anchor>
          </Text>
        )}
        {saidBy && (
          <Text size="sm" c="dimmed" style={WRAP}>
            {t("assets.toadie.saidBy", { name: saidBy })}
          </Text>
        )}
        {reference.note && (
          <Text size="sm" c="dimmed" style={{ whiteSpace: "pre-wrap", ...WRAP }}>
            {reference.note}
          </Text>
        )}
        <ToadieUsers reference={reference} address={address} />
      </Stack>
      {/* What is said above is changed where it is said: the row links there. */}
      {!reference.inherited && (
        <RowActionsMenu label={t("common.table.operationsAria", { name: menuName })}>
          <Menu.Item color="red" leftSection={<IconTrash size={14} />} onClick={onDelete}>
            {t("common.action.delete")}
          </Menu.Item>
        </RowActionsMenu>
      )}
    </Group>
  );
}

/** Why no owner follows from the entity of a row; an administrator can tie a team on Owners. */
function NoOwnerNote({ reason }: { reason: RowReason }) {
  const { t } = useTranslation();
  return (
    <Stack gap={2}>
      <Text size="sm" c="dimmed" style={WRAP}>
        {reason.why === "several"
          ? t("assets.toadie.owner.several")
          : t(reason.why === "untied" ? "assets.toadie.owner.untied" : "assets.toadie.owner.missing", {
              team: toadieTeamText(reason.team),
            })}
      </Text>
      {reason.why === "untied" && isAdmin() && (
        <Anchor component={RouterLink} to="/owners" size="sm" style={{ alignSelf: "flex-start" }}>
          {t("appShell.nav.owners")}
        </Anchor>
      )}
    </Stack>
  );
}
