import { Stack } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { Navigate } from "react-router-dom";
import { isAdmin } from "../api/session";
import MailSettingsCard from "../components/MailSettingsCard";
import PageHeader from "../components/PageHeader";

/** What an administrator sets for the whole installation, one card each. */
export default function Settings() {
  const { t } = useTranslation();
  if (!isAdmin()) return <Navigate to="/" replace />;
  return (
    <Stack gap="md">
      <PageHeader title={t("settings.title")} description={t("settings.subtitle")} />
      <MailSettingsCard />
    </Stack>
  );
}
