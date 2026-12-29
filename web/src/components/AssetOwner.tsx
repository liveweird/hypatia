import { useRef } from "react";
import { Alert, Anchor, Loader, Select, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { Asset } from "../api/assets";
import { useOwners } from "../hooks/useOwners";
import { inheritedInEffect, ownerInEffect } from "../utils/ownerInEffect";
import { loadErrorMessage } from "../utils/saveError";
import { toadieTeamText } from "../utils/toadieEntity";

const WRAP = { overflowWrap: "anywhere" } as const;

/**
 * Who answers for an asset (the owner in effect) and where that comes from: set by hand, given by a team of Toadie, or set or given
 * above. Where Toadie names another owner than the one set here by hand, it says which. Contact is plain text.
 */
export function AssetOwnerView({ asset }: { asset: Asset }) {
  const { t } = useTranslation();
  const shown = ownerInEffect(asset);
  const inherited = inheritedInEffect(asset);
  const fromToadie = asset.owner ? null : asset.toadieOwner;
  const otherOfToadie = asset.owner && asset.toadieOwner && asset.toadieOwner.owner.id !== asset.owner.id ? asset.toadieOwner.owner : null;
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
          {fromToadie && (
            <Text size="sm" c="dimmed" style={WRAP}>
              {t("assets.owner.fromToadie", { team: toadieTeamText(fromToadie.team) })}
            </Text>
          )}
          {inherited && (
            <Text size="sm" c="dimmed" style={WRAP}>
              {t(inherited.source === "TOADIE" ? "assets.owner.inheritedFromToadie" : "assets.owner.inheritedFrom", {
                kind: t(`catalog.kind.${inherited.from.kind}`).toLowerCase(),
              })}{" "}
              <Anchor component={RouterLink} to={`/assets/${inherited.from.id}`} size="sm">
                {inherited.from.name}
              </Anchor>
            </Text>
          )}
          {otherOfToadie && (
            // A stack of its own: what can be done about the difference goes under these words.
            <Stack gap={4} align="flex-start">
              <Text size="sm" style={WRAP}>
                {t("assets.owner.toadieSays", { name: otherOfToadie.name })}
              </Text>
            </Stack>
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

/** What a picker of owners says beneath itself when the list could not be read. */
export function OwnersLoadFailed({ error }: { error: unknown }) {
  const { t } = useTranslation();
  return (
    <Alert color="red" variant="light" title={t("assets.owner.loadFailed")}>
      {loadErrorMessage(error, t)}
    </Alert>
  );
}

/**
 * The owner of a database, schema or table, picked from the list. It loads like the classification picker does: disabled with a
 * loader until the list is there, the asset's own owner named meanwhile, an error beneath when it cannot be read.
 */
export function AssetOwnerSelect({ asset, value, onChange }: { asset: Asset; value: string | null; onChange: (id: string | null) => void }) {
  const { t } = useTranslation();
  const owners = useOwners();
  // What counts once the hand-set one is cleared.
  const fallback = ownerInEffect({ ...asset, owner: null });
  const fallbackText = asset.toadieOwner ? "assets.owner.fallsBackToToadie" : "assets.owner.fallsBackTo";
  const field = useRef<HTMLInputElement>(null);
  return (
    <>
      <Select
        ref={field}
        label={t("assets.field.owner")}
        description={fallback ? t(fallbackText, { name: fallback.name }) : t("assets.owner.hint")}
        placeholder={fallback ? t("assets.owner.placeholderInherited", { name: fallback.name }) : t("assets.owner.none")}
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
      {owners.isError && <OwnersLoadFailed error={owners.error} />}
    </>
  );
}
