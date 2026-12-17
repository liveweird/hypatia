import { Text, type TextProps } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { formatDateTime, relativeTimeAgo } from "../utils/relativeTime";

/**
 * A moment as relative text. The exact date and time are the title (the pointer's tooltip, and the description a screen reader
 * reads) and the machine-readable `dateTime`. It is no tab stop: a list shows one in every row, and the same moment is not
 * something the keyboard needs to reach.
 */
export default function TimeAgo({ at, size = "sm" }: { at: number; size?: TextProps["size"] }) {
  const { i18n } = useTranslation();
  return (
    <Text component="time" span size={size} dateTime={new Date(at).toISOString()} title={formatDateTime(at, i18n.language)}>
      {relativeTimeAgo(at, i18n.language)}
    </Text>
  );
}
