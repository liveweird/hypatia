import { Anchor, Stack } from "@mantine/core";
import PageHeader from "../components/PageHeader";
import { Link as RouterLink } from "react-router-dom";
import { useTranslation } from "react-i18next";

/**
 * The authenticated catch-all — without it, an unmatched URL matches no route at all, so
 * the Shell layout never mounts and the user gets a completely blank document. Registered as
 * the last `path="*"` child of the Shell route.
 */
export default function NotFound() {
  const { t } = useTranslation();
  return (
    <Stack gap="md">
      <PageHeader title={t("common.notFound.title")} description={t("common.notFound.message")} />
      <Anchor component={RouterLink} to="/">
        {t("common.notFound.backHome")}
      </Anchor>
    </Stack>
  );
}
