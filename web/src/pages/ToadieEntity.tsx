import { useState } from "react";
import { Alert, Button, Stack, Table, Text, Title } from "@mantine/core";
import { IconExternalLink, IconLink, IconPlugConnectedX } from "@tabler/icons-react";
import { useQuery } from "@tanstack/react-query";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { useLocation, useParams } from "react-router-dom";
import {
  listToadieMatches,
  TOADIE_REFERENCE_KINDS,
  type ToadieEntityState,
  type ToadieMatch,
  type ToadieReferenceKind,
} from "../api/toadie";
import AssetName from "../components/AssetName";
import ClassificationBadges from "../components/ClassificationBadges";
import DataTable from "../components/DataTable";
import EmptyState from "../components/EmptyState";
import HintedBadge from "../components/HintedBadge";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import TimeAgo from "../components/TimeAgo";
import ToadieLinkItModal from "../components/ToadieLinkItModal";
import ToadieReadingStatus from "../components/ToadieReadingStatus";
import ToadieStateNote from "../components/ToadieStateNote";
import { useLastPageFallback } from "../hooks/usePagedSort";
import { useToadieAddress } from "../hooks/useToadieAddress";
import { assetPlace } from "../utils/assetPlace";
import { inheritedInEffect, ownerInEffect } from "../utils/ownerInEffect";
import { loadErrorMessage } from "../utils/saveError";
import { toadieTitleText } from "../utils/toadieEntity";
import { toadieEntityOfPath, toadieEntityUrl } from "../utils/toadieLinks";

const GROUP_LABELS: Record<ToadieReferenceKind, ParseKeys> = { SAME: "assets.toadie.group.SAME", USED_BY: "assets.toadie.group.USED_BY" };
const WRAP = { overflowWrap: "anywhere" } as const;
const PAGE_SIZES = [25, 50, 100] as const;

/**
 * `/toadie/:blueprint/:identifier`: the way in from Toadie. Toadie shows this address on its own entity page, as a calculated
 * property made of its own identifier (`<hypatia>/toadie/<blueprint>/` + the identifier as one percent-encoded path segment), so that
 * it stores and syncs nothing. **The address is a public, stable contract between the two apps** (`.claude/docs/web/toadie.md`
 * "The page Toadie opens"); renaming it breaks every entity page over there. It is pinned on the route in `App.tsx` and guarded by
 * `e2e/tests/toadie-entity.spec.ts`.
 *
 * It shows what is linked to the entity, in two groups, and never redirects, not even for one match: the relation (the same as, or
 * used by) is what the person came to read. Nothing linked is a plain empty state, not an error. Where the server reads Toadie the
 * page is named after the entity's title and says when the entity is gone or unknown, also when nothing is linked. An identifier can hold a slash
 * (`%2F`), a plus, a colon or a percent sign, so it is decoded exactly once and goes to the server as a query VALUE, never as a path
 * segment. (React Router's own parameters are already decoded and it decodes `%252F` a second time, which is why the address is read
 * as it was written.)
 */
export default function ToadieEntity() {
  const params = useParams<{ blueprint: string; identifier: string }>();
  // Decoded once from the address as it was written (see toadieEntityOfPath); the router's own parameters are the fallback.
  const { pathname } = useLocation();
  const { blueprint = "", identifier = "" } = toadieEntityOfPath(pathname) ?? params;
  // Keyed by the entity: going from one to another starts over, on page one and with no form open.
  return <EntityMatches key={JSON.stringify([blueprint, identifier])} blueprint={blueprint} identifier={identifier} />;
}

function EntityMatches({ blueprint, identifier }: { blueprint: string; identifier: string }) {
  const { t } = useTranslation();
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState<number>(PAGE_SIZES[0]);
  const [linking, setLinking] = useState(false);

  // Without the address of Toadie the page still says what is linked, but cannot link back (the asset page shows nothing then) nor open it.
  const address = useToadieAddress() ?? null;
  const matches = useQuery({
    queryKey: ["assets", "toadie", "entity", blueprint, identifier, page, pageSize],
    queryFn: () => listToadieMatches({ blueprint, identifier, page, pageSize }),
    enabled: blueprint !== "" && identifier !== "",
  });
  useLastPageFallback(matches.data, { page, pageSize, setPage });

  const items = matches.data?.items ?? [];
  const groups = TOADIE_REFERENCE_KINDS.map((kind) => ({ kind, rows: items.filter((match) => match.kind === kind) })).filter(
    (group) => group.rows.length > 0,
  );
  const total = matches.data?.total ?? 0;
  // Every answer says what the entity is; the last one is kept while another page is read, so that the heading does not change back.
  const [known, setKnown] = useState<ToadieEntityState>();
  if (matches.data && matches.data.entity !== known) setKnown(matches.data.entity);
  // The names as the server's copy of Toadie spells them, or, until it has said, as the address has them.
  const names = known ?? { blueprint, identifier };
  const title = known ? toadieTitleText(known) : null;

  return (
    <Stack gap="md">
      <PageHeader
        title={title === null ? t("assets.toadie.page.title", names) : t("assets.toadie.page.titleNamed", { title })}
        description={t(title === null ? "assets.toadie.page.description" : "assets.toadie.page.descriptionNamed", names)}
        backTo={{ to: "/databases", label: t("assets.toadie.page.back") }}
        actions={
          address ? (
            <>
              {/* An entity that is no longer in Toadie has no page there to open. */}
              {known?.toadieState !== "GONE" && (
                <Button
                  component="a"
                  href={toadieEntityUrl(address, names.blueprint, names.identifier)}
                  target="_blank"
                  rel="noopener noreferrer"
                  variant="default"
                  leftSection={<IconExternalLink size={16} />}
                >
                  {t("assets.toadie.page.open")}
                </Button>
              )}
              <Button leftSection={<IconLink size={16} />} onClick={() => setLinking(true)}>
                {t("assets.toadie.page.linkIt")}
              </Button>
            </>
          ) : undefined
        }
      />
      {known && <ToadieStateNote state={known.toadieState} goneSince={known.goneSince} />}
      {matches.isError && (
        <Alert color="red" variant="light" title={t("assets.toadie.page.loadFailed")}>
          {loadErrorMessage(matches.error, t)}
        </Alert>
      )}
      {matches.isLoading && <LoadingBlock />}
      {matches.data && total === 0 && (
        <EmptyState
          icon={IconPlugConnectedX}
          label={t("assets.toadie.page.empty", names)}
          hint={address ? t("assets.toadie.page.emptyHint") : undefined}
        />
      )}
      {groups.map(({ kind, rows }) => (
        <Stack key={kind} gap="xs">
          <Title order={3} size="h4">
            {t(GROUP_LABELS[kind])}
          </Title>
          <Table.ScrollContainer minWidth={900}>
            <DataTable label={t(GROUP_LABELS[kind])}>
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>{t("common.field.name")}</Table.Th>
                  <Table.Th>{t("assets.field.place")}</Table.Th>
                  <Table.Th>{t("assets.field.classifications")}</Table.Th>
                  <Table.Th>{t("assets.field.owner")}</Table.Th>
                  <Table.Th miw={200}>{t("assets.toadie.page.note")}</Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {rows.map((match) => (
                  <MatchRow key={match.id} match={match} />
                ))}
              </Table.Tbody>
            </DataTable>
          </Table.ScrollContainer>
        </Stack>
      ))}
      {total > 0 && (
        <PaginationBar
          total={total}
          page={page}
          pageSize={pageSize}
          onPageChange={setPage}
          onPageSizeChange={(size) => {
            setPageSize(size);
            setPage(1);
          }}
          pageSizes={PAGE_SIZES}
        />
      )}
      <ToadieReadingStatus />
      {address && <ToadieLinkItModal blueprint={blueprint} identifier={identifier} opened={linking} onClose={() => setLinking(false)} />}
    </Stack>
  );
}

function MatchRow({ match }: { match: ToadieMatch }) {
  const { t } = useTranslation();
  const asset = match.asset;
  const place = assetPlace(asset);
  return (
    <Table.Tr>
      <Table.Td>
        <AssetName asset={asset} />
      </Table.Td>
      <Table.Td>
        <Text size="sm" c="dimmed" style={WRAP}>
          {t(`catalog.kind.${asset.kind}`)}
          {place && ` · ${place}`}
        </Text>
      </Table.Td>
      <Table.Td>
        <ClassificationBadges
          own={asset.classifications}
          inherited={asset.inheritedClassifications}
          fromColumns={asset.columnClassifications}
          tabStops={false}
        />
      </Table.Td>
      <Table.Td>
        <OwnerCell asset={asset} />
      </Table.Td>
      <Table.Td>
        {match.note && (
          <Text size="sm" style={{ whiteSpace: "pre-wrap", ...WRAP }}>
            {match.note}
          </Text>
        )}
        <Text size="xs" c="dimmed" style={WRAP}>
          {match.createdByName ? t("assets.toadie.saidBy", { name: match.createdByName }) : t("assets.toadie.page.saidByGone")}{" "}
          <TimeAgo at={match.createdAt} size="xs" />
        </Text>
      </Table.Td>
    </Table.Tr>
  );
}

/** The owner in effect and how to reach them: the asset's own as text, one from above outlined and saying where it is set. */
function OwnerCell({ asset }: { asset: ToadieMatch["asset"] }) {
  const { t } = useTranslation();
  const shown = ownerInEffect(asset);
  const inherited = inheritedInEffect(asset);
  if (!shown) return <Text size="sm">—</Text>;
  return (
    <Stack gap={2}>
      {inherited ? (
        <HintedBadge
          color="gray"
          variant="outline"
          size="sm"
          label={shown.name}
          hint={`${t("assets.owner.inheritedFrom", { kind: t(`catalog.kind.${inherited.from.kind}`).toLowerCase() })} ${inherited.from.name}`}
          tabStop={false}
        />
      ) : (
        <Text size="sm" style={WRAP}>
          {shown.name}
        </Text>
      )}
      {shown.contact && (
        <Text size="xs" c="dimmed" style={WRAP}>
          {shown.contact}
        </Text>
      )}
    </Stack>
  );
}

