import { useState } from "react";
import { Stack } from "@mantine/core";
import { useDebouncedValue } from "@mantine/hooks";
import { useTranslation } from "react-i18next";
import ClearableTextInput from "../components/ClearableTextInput";
import ExplorerSearch from "../components/ExplorerSearch";
import ExplorerTree from "../components/ExplorerTree";
import PageHeader from "../components/PageHeader";
import { FILTER_TEXT_MAX_LENGTH } from "../hooks/useStoredState";

export default function Explorer() {
  const { t } = useTranslation();
  const [q, setQ] = useState("");
  const [debounced] = useDebouncedValue(q.trim(), 300);

  return (
    <Stack gap="md">
      <PageHeader title={t("assets.explorer.title")} description={t("assets.explorer.description")} />
      <ClearableTextInput
        label={t("assets.explorer.search")}
        placeholder={t("assets.explorer.searchPlaceholder")}
        value={q}
        onChange={setQ}
        clearLabel={t("assets.explorer.clearSearch")}
        maxLength={FILTER_TEXT_MAX_LENGTH}
      />
      {debounced ? <ExplorerSearch q={debounced} /> : <ExplorerTree />}
    </Stack>
  );
}
