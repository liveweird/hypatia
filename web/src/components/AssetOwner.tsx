import { useRef } from "react";
import { Alert, Anchor, Button, Group, Loader, Select, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { Asset } from "../api/assets";
import type { OwnerAnswer } from "../api/ownerQuestions";
import { useFocusAfterFailure, useFocusAfterRemoval } from "../hooks/useFocusAfterRemoval";
import { ownerAnswerError, type useOwnerAnswer } from "../hooks/useOwnerAnswer";
import { useOwners } from "../hooks/useOwners";
import { inheritedInEffect, ownerInEffect } from "../utils/ownerInEffect";
import { loadErrorMessage } from "../utils/saveError";
import { toadieTeamText } from "../utils/toadieEntity";

const WRAP = { overflowWrap: "anywhere" } as const;
/** A button that says an owner's name takes as many lines as the name needs. */
const WRAPPING_BUTTON = { root: { height: "auto", minHeight: 30, maxWidth: "100%" }, label: { whiteSpace: "normal", ...WRAP } } as const;

/**
 * Who answers for an asset (the owner in effect) and where that comes from: set by hand, given by a team of Toadie, or set or given
 * above. Where Toadie names another owner than the one set here by hand, it says which, and asks which of the two counts. Contact is
 * plain text. The keyboard never stays nowhere: what an answer takes away gives it to the whole of this.
 *
 * [answering] is the caller's `useOwnerAnswer`, held where it outlives this view: an answer is still under way, and its failure still
 * to be said, when something else has taken the view's place.
 */
export function AssetOwnerView({ asset, answering }: { asset: Asset; answering: ReturnType<typeof useOwnerAnswer> }) {
  const { t } = useTranslation();
  const shown = ownerInEffect(asset);
  const inherited = inheritedInEffect(asset);
  const fromToadie = asset.owner ? null : asset.toadieOwner;
  const otherOfToadie = asset.owner && asset.toadieOwner && asset.toadieOwner.owner.id !== asset.owner.id ? asset.toadieOwner.owner : null;
  const whole = useRef<HTMLDivElement>(null);
  const keepButton = useRef<HTMLButtonElement>(null);
  const followButton = useRef<HTMLButtonElement>(null);
  const pressing = useFocusAfterRemoval(whole);
  const pressed = answering.variables?.answer === "keep" ? keepButton : followButton;
  useFocusAfterFailure(answering.isError, () => pressed.current ?? whole.current);
  const answer = (chosen: OwnerAnswer) => {
    if (!asset.owner || !otherOfToadie) return;
    pressing();
    answering.mutate({ assetId: asset.id, answer: chosen, pair: { ownerId: asset.owner.id, toadieOwnerId: otherOfToadie.id } });
  };
  const button = (chosen: OwnerAnswer, label: string) => (
    <Button
      ref={chosen === "keep" ? keepButton : followButton}
      size="xs"
      variant="default"
      styles={WRAPPING_BUTTON}
      loading={answering.isPending && answering.variables.answer === chosen}
      disabled={answering.isPending}
      onClick={() => answer(chosen)}
    >
      {label}
    </Button>
  );
  const question = asset.ownerQuestion;
  return (
    <Stack gap={2} ref={whole} tabIndex={-1} role="group" aria-label={t("assets.field.owner")}>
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
              {question?.state === "KEPT" && (
                <Text size="sm" c="dimmed" style={WRAP}>
                  {t("assets.owner.keptBy", { name: question.keptByName ?? "—" })}
                </Text>
              )}
              {question && (
                <Group gap="xs">
                  {question.state === "OPEN" && button("keep", t("assets.owner.keep", { name: asset.owner?.name }))}
                  {button("follow", t("assets.owner.follow"))}
                </Group>
              )}
            </Stack>
          )}
        </>
      ) : (
        <Text size="sm" c="dimmed">
          {t("assets.owner.none")}
        </Text>
      )}
      {/* Outside of what the question is in: after a refusal the owners, read again, may have nothing left to ask. */}
      {answering.isError && (
        <Alert color="red" variant="light">
          {ownerAnswerError(answering.error, t)}
        </Alert>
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
