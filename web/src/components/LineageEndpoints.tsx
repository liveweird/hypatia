import { useId, useState } from "react";
import { Stack, Text, TextInput, Title, UnstyledButton } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { LineageTable } from "../api/lineage";
import { FILTER_TEXT_MAX_LENGTH } from "../hooks/useStoredState";
import { endpoints, placeOf, qualifiedName, type LineageModel } from "../utils/lineageGraph";
import { foldDiacritics } from "../utils/text";
import AssetIcon from "./AssetIcon";

/** How many tables one of the two lists shows; the rest are counted and found by searching. */
const LIST_LIMIT = 100;

function Entry({ table, onFocus }: { table: LineageTable; onFocus: (tableId: number) => void }) {
  const { t } = useTranslation();
  const hintId = useId();
  return (
    <li>
      {/* Named by what it shows; what a press does is its description. */}
      <UnstyledButton
        w="100%"
        px={6}
        py={3}
        aria-describedby={hintId}
        onClick={() => onFocus(table.id)}
        style={{ display: "flex", gap: 6, alignItems: "flex-start", borderRadius: "var(--mantine-radius-sm)" }}
      >
        <AssetIcon kind="TABLE" tableType={table.tableType} style={{ flexShrink: 0, marginTop: 2 }} />
        <span style={{ minWidth: 0, overflowWrap: "anywhere" }}>
          <Text size="sm" component="span" display="block">
            {table.name}
          </Text>{" "}
          <Text size="xs" c="dimmed" component="span" display="block">
            {placeOf(table)}
          </Text>
        </span>
      </UnstyledButton>
      <span id={hintId} hidden>
        {t("lineage.ends.focus", { name: table.name })}
      </span>
    </li>
  );
}

function EndList({
  title,
  hint,
  tables,
  search,
  onFocus,
}: {
  title: string;
  hint: string;
  tables: LineageTable[];
  search: string;
  onFocus: (tableId: number) => void;
}) {
  const { t } = useTranslation();
  const found = tables.filter((table) => foldDiacritics(qualifiedName(table)).includes(search));
  return (
    <Stack gap={4} component="section" aria-label={title}>
      <Title order={4} size="h6">
        {title}
      </Title>
      <Text size="xs" c="dimmed">
        {hint}
      </Text>
      {found.length === 0 ? (
        <Text size="xs">{t(tables.length === 0 ? "lineage.ends.none" : "lineage.ends.noMatch")}</Text>
      ) : (
        <Stack component="ul" gap={2} m={0} p={0} style={{ listStyle: "none" }}>
          {found.slice(0, LIST_LIMIT).map((table) => (
            <Entry key={table.id} table={table} onFocus={onFocus} />
          ))}
        </Stack>
      )}
      {found.length > LIST_LIMIT && (
        <Text size="xs" c="dimmed">
          {t("lineage.ends.more", { count: found.length - LIST_LIMIT })}
        </Text>
      )}
    </Stack>
  );
}

/** Where the flows on screen start and where they end, searchable; choosing one puts it in focus. */
export default function LineageEndpoints({ model, onFocus }: { model: LineageModel; onFocus: (tableId: number) => void }) {
  const { t } = useTranslation();
  const [text, setText] = useState("");
  const { starts, ends } = endpoints(model);
  const search = foldDiacritics(text.trim());
  return (
    <Stack gap="sm">
      <Title order={3} size="h5">
        {t("lineage.ends.title")}
      </Title>
      <Text size="xs" c="dimmed">
        {t("lineage.ends.scope")}
      </Text>
      <TextInput
        size="xs"
        aria-label={t("lineage.ends.search")}
        placeholder={t("lineage.ends.search")}
        value={text}
        onChange={(event) => setText(event.currentTarget.value)}
        maxLength={FILTER_TEXT_MAX_LENGTH}
      />
      <EndList title={t("lineage.ends.starts")} hint={t("lineage.ends.startsHint")} tables={starts} search={search} onFocus={onFocus} />
      <EndList title={t("lineage.ends.ends")} hint={t("lineage.ends.endsHint")} tables={ends} search={search} onFocus={onFocus} />
    </Stack>
  );
}
