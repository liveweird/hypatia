import { Code, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { OwnerTeam as Team } from "../api/owners";
import { toadieTitle } from "../utils/toadieEntity";
import MarkedName from "./MarkedName";
import ToadieStateNote from "./ToadieStateNote";

/**
 * The team of Toadie an owner is tied to: its name and identifier as far as Hypatia knows them, that it is gone, and that the
 * owner could not take its title as the name.
 */
export default function OwnerTeam({ team }: { team: Team }) {
  const { t } = useTranslation();
  // Null where the identifier says it all, which then stands alone.
  const title = toadieTitle(team);
  return (
    <Stack gap={2} align="flex-start">
      {title !== null && (
        <Text size="sm" style={{ overflowWrap: "anywhere" }}>
          <MarkedName text={title} />
        </Text>
      )}
      {team.identifier !== "" && (
        <Code style={{ overflowWrap: "anywhere" }}>
          <MarkedName text={team.identifier} />
        </Code>
      )}
      <ToadieStateNote state={team.state} goneSince={team.goneSince} />
      {!team.nameFollows && <Text size="xs">{t("owners.team.nameNotTaken")}</Text>}
    </Stack>
  );
}
