import { useId, useState } from "react";
import { Alert, Box, Button, Group, List, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { Suggestion } from "../api/suggestions";
import { useOwnerEffectWords } from "../hooks/useOwnerEffectWords";
import { changeLabelKey, type OwnerRisks, type OwnerTogether } from "../utils/suggestionRules";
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

/** One row that can change an owner: what it is, and what it would do. */
function OwnerChangeItem({ row }: { row: Suggestion }) {
  const { t } = useTranslation();
  const words = useOwnerEffectWords(row);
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
      {words}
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

/**
 * What an approval of several can do to who owns something (`ownerRisks`): how many of its rows can change an owner, each approved on
 * its own, how many set an owner other than Toadie's, and for how many assets several rows are about the owner, whose effect together
 * is not worked out; and which they are. The numbers are never added up. It is a warning, not a promise, and nothing where there is
 * nothing to say.
 */
export default function SuggestionOwnerChanges({ changing, together, differing }: OwnerRisks) {
  const { t, i18n } = useTranslation();
  const [shown, setShown] = useState(false);
  const listId = useId();
  const alone = [...changing, ...differing];
  if (alone.length === 0 && together.length === 0) return null;
  const format = (count: number) => count.toLocaleString(i18n.language);
  const listed = alone.length + together.reduce((sum, { count }) => sum + count, 0);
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
            {differing.length > 0 && (
              <Text size="sm">
                {t("suggestions.bulk.ownerDiffers", {
                  count: differing.length,
                  formatted: format(differing.length),
                  page: t("owners.questions.title"),
                })}
              </Text>
            )}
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
            </Stack>
          </Box>
        )}
      </Stack>
    </Alert>
  );
}
