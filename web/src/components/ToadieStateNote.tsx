import { Badge, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { ToadieState } from "../api/toadie";
import { formatDateTime } from "../utils/relativeTime";

const START = { alignSelf: "flex-start" } as const;

/**
 * What the server's copy of Toadie says is wrong with an entity, in words: that it is no longer there (since when, where that is
 * known), or that the last reading had none of that name. Nothing for an entity that is there, and nothing where nothing was read.
 * `bare` leaves the badge alone, without what a mistyped or newer name explains: a suggestion's entity may also have been removed.
 */
export default function ToadieStateNote({ state, goneSince, bare = false }: { state: ToadieState; goneSince: number | null; bare?: boolean }) {
  const { t, i18n } = useTranslation();
  if (state === "GONE") {
    return (
      <Badge color="gray" size="sm" tt="none" style={START}>
        {goneSince === null
          ? t("assets.toadie.state.gone")
          : t("assets.toadie.state.goneSince", { time: formatDateTime(goneSince, i18n.language) })}
      </Badge>
    );
  }
  if (state === "UNKNOWN") {
    return (
      <Stack gap={2}>
        <Badge color="orange" size="sm" tt="none" style={START}>
          {t("assets.toadie.state.unknown")}
        </Badge>
        {!bare && (
          <Text size="sm" c="dimmed">
            {t("assets.toadie.state.unknownHint")}
          </Text>
        )}
      </Stack>
    );
  }
  return null;
}
