import { Alert } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { ViewLink } from "../hooks/useViewFilters";

/** One quiet note on a page that was opened from a link some of which no longer applies (a deleted database, a word that is not one). */
export default function LinkNote({ link }: { link: ViewLink }) {
  const { t } = useTranslation();
  if (!link.note) return null;
  return (
    <Alert color="orange" variant="light" role="note" py={6} my="xs" withCloseButton closeButtonLabel={t("common.link.dismiss")} onClose={link.dismissNote}>
      {t("common.link.left")}
    </Alert>
  );
}
