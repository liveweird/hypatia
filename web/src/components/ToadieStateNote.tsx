import { Badge, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { ToadieState } from "../api/toadie";
import { formatDateTime } from "../utils/relativeTime";

const START = { alignSelf: "flex-start" } as const;

/**
 * What the server's copy of Toadie says is wrong with an entity, in words: that it is no longer there (since when, where that is
 * known), or that the last reading had none of that name. Nothing for an entity that is there, and nothing where nothing was read.
 */
export default function ToadieStateNote({ state, goneSince }: { state: ToadieState; goneSince: number | null }) {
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
        <Text size="sm" c="dimmed">
          {t("assets.toadie.state.unknownHint")}
        </Text>
      </Stack>
    );
  }
  return null;
}
