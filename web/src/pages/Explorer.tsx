import { Group, Stack } from "@mantine/core";
import { useTranslation } from "react-i18next";
import ClearableTextInput from "../components/ClearableTextInput";
import CopyLinkButton from "../components/CopyLinkButton";
import ExplorerSearch from "../components/ExplorerSearch";
import ExplorerTree from "../components/ExplorerTree";
import LinkNote from "../components/LinkNote";
import PageHeader from "../components/PageHeader";
import { FILTER_TEXT_MAX_LENGTH } from "../hooks/useStoredState";
import { useViewFilters } from "../hooks/useViewFilters";
import { EXPLORER_FIELDS } from "../utils/filterFields";

export default function Explorer() {
  const { t } = useTranslation();
  // The search is in the page's address (and, unlike the lists' filters, not remembered), applied after the debounce.
  const { values, applied, set, link } = useViewFilters("explorer", EXPLORER_FIELDS);

  return (
    <Stack gap="md">
      <PageHeader title={t("assets.explorer.title")} description={t("assets.explorer.description")} />
      <Group align="flex-end" gap="xs" wrap="wrap">
        <ClearableTextInput
          label={t("assets.explorer.search")}
          placeholder={t("assets.explorer.searchPlaceholder")}
          value={values.q}
          onChange={(q) => set({ q })}
          clearLabel={t("assets.explorer.clearSearch")}
          maxLength={FILTER_TEXT_MAX_LENGTH}
        />
        <CopyLinkButton link={link} />
      </Group>
      <LinkNote link={link} />
      {applied.q ? <ExplorerSearch q={applied.q} /> : <ExplorerTree />}
    </Stack>
  );
}
