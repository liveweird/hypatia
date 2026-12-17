import { useRef } from "react";
import { Alert, Anchor, Loader, Select, Stack, Text } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { Asset } from "../api/assets";
import { OWNERS_KEY, listOwners } from "../api/owners";
import { loadErrorMessage } from "../utils/saveError";

const WRAP = { overflowWrap: "anywhere" } as const;

/** Who answers for an asset: its own owner, else the nearest one above it and where that is set. Contact is plain text. */
export function AssetOwnerView({ asset }: { asset: Asset }) {
  const { t } = useTranslation();
  const from = asset.owner ? null : (asset.inheritedOwner?.from ?? null);
  const shown = asset.owner ?? asset.inheritedOwner?.owner ?? null;
  return (
    <Stack gap={2}>
      <Text size="sm" fw={600}>
        {t("assets.field.owner")}
      </Text>
      {shown ? (
        <>
          <Text size="sm" style={WRAP}>
            {shown.name}
          </Text>
          {shown.contact && (
            <Text size="sm" c="dimmed" style={WRAP}>
              {shown.contact}
            </Text>
          )}
          {from && (
            <Text size="sm" c="dimmed" style={WRAP}>
              {t("assets.owner.inheritedFrom", { kind: t(`catalog.kind.${from.kind}`).toLowerCase() })}{" "}
              <Anchor component={RouterLink} to={`/assets/${from.id}`} size="sm">
                {from.name}
              </Anchor>
            </Text>
          )}
        </>
      ) : (
        <Text size="sm" c="dimmed">
          {t("assets.owner.none")}
        </Text>
      )}
    </Stack>
  );
}

/**
 * The owner of a database, schema or table, picked from the list. It loads like the classification picker does: disabled with a
 * loader until the list is there, the asset's own owner named meanwhile, an error beneath when it cannot be read.
 */
export function AssetOwnerSelect({ asset, value, onChange }: { asset: Asset; value: string | null; onChange: (id: string | null) => void }) {
  const { t } = useTranslation();
  const owners = useQuery({ queryKey: OWNERS_KEY, queryFn: listOwners });
  const inherited = asset.inheritedOwner;
  const field = useRef<HTMLInputElement>(null);
  return (
    <>
      <Select
        ref={field}
        label={t("assets.field.owner")}
        description={inherited ? t("assets.owner.fallsBackTo", { name: inherited.owner.name }) : t("assets.owner.hint")}
        placeholder={inherited ? t("assets.owner.placeholderInherited", { name: inherited.owner.name }) : t("assets.owner.none")}
        data={(owners.data ?? (asset.owner ? [asset.owner] : [])).map((o) => ({ value: String(o.id), label: o.name }))}
        value={value}
        onChange={onChange}
        disabled={owners.data === undefined}
        rightSection={owners.isPending ? <Loader size="xs" role="status" aria-label={t("common.loading")} /> : undefined}
        searchable
        clearable
        allowDeselect={false}
        // The clear button goes away with the value; the keyboard stays in the field.
        onClear={() => field.current?.focus()}
        clearButtonProps={{ "aria-label": t("assets.owner.clear"), tabIndex: 0, "aria-hidden": false }}
      />
      {owners.isError && (
        <Alert color="red" variant="light" title={t("assets.owner.loadFailed")}>
          {loadErrorMessage(owners.error, t)}
        </Alert>
      )}
    </>
  );
}
