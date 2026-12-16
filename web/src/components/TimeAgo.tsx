import { Text, Tooltip } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";

/** A moment as relative text with the exact date and time on hover. */
export default function TimeAgo({ at }: { at: number }) {
  const { i18n } = useTranslation();
  return (
    <Tooltip label={formatDateTime(at, i18n.language)}>
      <Text span size="sm">
        {relativeTimeAgo(at, i18n.language)}
      </Text>
    </Tooltip>
  );
}
