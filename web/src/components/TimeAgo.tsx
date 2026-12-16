import { Text, Tooltip, type TextProps } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";

/** A moment as relative text with the exact date and time on hover. */
export default function TimeAgo({ at, size = "sm" }: { at: number; size?: TextProps["size"] }) {
  const { i18n } = useTranslation();
  return (
    <Tooltip label={formatDateTime(at, i18n.language)}>
      <Text span size={size}>
        {relativeTimeAgo(at, i18n.language)}
      </Text>
    </Tooltip>
  );
}
