import { useId, useState } from "react";
import { Alert, Box, Button, Group, List, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { Suggestion } from "../api/suggestions";
import { useOwnerEffectWords } from "../hooks/useOwnerEffectWords";
import { changeLabelKey, type OwnerDiffering, type OwnerRisks, type OwnerTogether } from "../utils/suggestionRules";
import { toadieKeys } from "../utils/toadieEntity";
import MarkedName from "./MarkedName";

/** The path of the asset, whole: a name alone ("public") is the same in many databases. */
function AssetPath({ path }: { path: string }) {
  return (
    <>
      <Text size="sm" span fw={500}>
        <MarkedName text={path} />
      </Text>
      {": "}
    </>
  );
}

/** One row that can change an owner: what it is, and what it would do (`words`, where that is not what it does on its own). */
function OwnerChangeItem({ row, words }: { row: Suggestion; words?: string }) {
  const { t } = useTranslation();
  const alone = useOwnerEffectWords(row);
  return (
    <List.Item style={{ overflowWrap: "anywhere" }}>
      <AssetPath path={row.asset.path} />
      {t(changeLabelKey(row))}
      {row.reference && (
        <>
          {" ("}
          <MarkedName text={toadieKeys(row.reference)} />
          {")"}
        </>
      )}
      {". "}
      {words ?? alone}
    </List.Item>
  );
}

/** One asset that several of the rows are about. */
function OwnerTogetherItem({ asset, count }: OwnerTogether) {
  const { t, i18n } = useTranslation();
  return (
    <List.Item style={{ overflowWrap: "anywhere" }}>
      <AssetPath path={asset.path} />
      {t("suggestions.bulk.ownerTogetherAsset", { count, formatted: count.toLocaleString(i18n.language) })}
    </List.Item>
  );
}

/** A row whose owner is compared with what Toadie will name after the `SAME` rows of its asset are approved with it. */
type WithReferences = Exclude<OwnerDiffering, { toadie: "NOW" }>;

function WithReferencesItem({ differing }: { differing: WithReferences }) {
  const { t } = useTranslation();
  const page = t("owners.questions.title");
  const words =
    differing.toadie === "THEN"
      ? t("suggestions.owner.toadieWillDiffer", { name: differing.name, page })
      : t("suggestions.owner.toadieMayDiffer", { page });
  return <OwnerChangeItem row={differing.row} words={words} />;
}

/** How many rows set an owner other than the one Toadie names or will name, and how many may: two numbers, each row in one. */
function DifferingCounts({ differing }: Pick<OwnerRisks, "differing">) {
  const { t, i18n } = useTranslation();
  const page = t("owners.questions.title");
  const values = (count: number) => ({ count, formatted: count.toLocaleString(i18n.language), page });
  const may = differing.filter(({ toadie }) => toadie === "MAY").length;
  const sure = differing.length - may;
  // "will name once these are approved" is true of every sure row, "names" only where nothing sent with any of them changes it.
  const later = differing.some(({ toadie }) => toadie === "THEN");
  return (
    <>
      {sure > 0 && <Text size="sm">{t(later ? "suggestions.bulk.ownerWillDiffer" : "suggestions.bulk.ownerDiffers", values(sure))}</Text>}
      {may > 0 && <Text size="sm">{t("suggestions.bulk.ownerMayDiffer", values(may))}</Text>}
    </>
  );
}

/**
 * What an approval of several can do to who owns something (`ownerRisks`): how many of its rows can change an owner, each approved on
 * its own, how many set an owner other than the one Toadie names or will name, and for how many assets several rows are about the
 * owner, whose effect together is not worked out; and which they are. The numbers are never added up. It is a warning, not a promise,
 * and nothing where there is nothing to say.
 */
export default function SuggestionOwnerChanges({ changing, together, differing }: OwnerRisks) {
  const { t, i18n } = useTranslation();
  const [shown, setShown] = useState(false);
  const listId = useId();
  if (changing.length === 0 && differing.length === 0 && together.length === 0) return null;
  const format = (count: number) => count.toLocaleString(i18n.language);
  // What a row does on its own, and apart from it what it does with the references approved together with it.
  const alone = [...changing, ...differing.filter(({ toadie }) => toadie === "NOW").map(({ row }) => row)];
  const withReferences = differing.filter((entry): entry is WithReferences => entry.toadie !== "NOW");
  const listed = alone.length + withReferences.length + together.reduce((sum, { count }) => sum + count, 0);
  return (
    // A note, not an alert: it is read where it stands and interrupts nothing.
    <Alert color="orange" variant="light" py={6} role="note">
      <Stack gap="xs">
        <Group justify="space-between" gap="sm">
          <Stack gap={2}>
            {changing.length > 0 && (
              <Text size="sm">{t("suggestions.bulk.ownerChange", { count: changing.length, formatted: format(changing.length) })}</Text>
            )}
            {together.length > 0 && (
              <Text size="sm">{t("suggestions.bulk.ownerTogether", { count: together.length, formatted: format(together.length) })}</Text>
            )}
            <DifferingCounts differing={differing} />
          </Stack>
          <Button
            size="compact-xs"
            variant="default"
            aria-expanded={shown}
            aria-controls={shown ? listId : undefined}
            onClick={() => setShown(!shown)}
          >
            {shown ? t("suggestions.text.showLess") : t("suggestions.bulk.showOwnerChange", { count: listed })}
          </Button>
        </Group>
        {shown && (
          // Scrolls in itself, so that a long list does not push the decisions away; focusable, so that the keyboard can scroll it.
          <Box id={listId} mah={240} style={{ overflowY: "auto" }} tabIndex={0} role="group" aria-label={t("suggestions.bulk.ownerList")}>
            <Stack gap="xs">
              {together.length > 0 && (
                <List size="sm" spacing={4}>
                  {together.map(({ asset, count }) => (
                    <OwnerTogetherItem key={asset.id} asset={asset} count={count} />
                  ))}
                </List>
              )}
              {alone.length > 0 && (
                <>
                  <Text size="sm">{t("suggestions.bulk.ownerEachAlone")}</Text>
                  <List size="sm" spacing={4}>
                    {alone.map((row) => (
                      <OwnerChangeItem key={row.id} row={row} />
                    ))}
                  </List>
                </>
              )}
              {withReferences.length > 0 && (
                <>
                  <Text size="sm">{t("suggestions.bulk.ownerWithReferences")}</Text>
                  <List size="sm" spacing={4}>
                    {withReferences.map((entry) => (
                      <WithReferencesItem key={entry.row.id} differing={entry} />
                    ))}
                  </List>
                </>
              )}
            </Stack>
          </Box>
        )}
      </Stack>
    </Alert>
  );
}
