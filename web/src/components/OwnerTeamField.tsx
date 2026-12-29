import { useRef } from "react";
import { Checkbox, Stack, Text } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import type { OwnerTeam as Team } from "../api/owners";
import { TOADIE_ENTITIES_KEY, searchToadieEntities } from "../api/toadie";
import { useFocusAfterRemoval } from "../hooks/useFocusAfterRemoval";
import { useToadieReading } from "../hooks/useToadieReading";
import { TOADIE_SEARCH_MAX } from "../utils/limits";
import type { TeamChoice } from "../utils/ownerTeam";
import { toadieTitleText } from "../utils/toadieEntity";
import OwnerTeam from "./OwnerTeam";
import SearchPicker, { type PickedOption } from "./SearchPicker";

// A gone team's place in the picker. No identifier holds a space, so a team made again under the old identifier is another option,
// and picking it ties anew.
const GONE_VALUE = " gone";

/** Its own key: the search of all entities is cached by the term alone. */
const TEAMS_KEY = [...TOADIE_ENTITIES_KEY, "_team"] as const;

async function findTeams(term: string) {
  const found = await searchToadieEntities(term, "_team");
  const options = found.items.map((entity) => {
    const title = toadieTitleText(entity);
    return { value: entity.identifier, label: title === null ? entity.identifier : `${title} (${entity.identifier})` };
  });
  return { options, more: found.truncated, copyRead: found.copyRead };
}

/** The tie that is there, as the picker holds it. */
function tiedOption(team: Team, t: TFunction): PickedOption {
  const name = toadieTitleText(team) ?? team.identifier;
  if (team.state === "CURRENT") return { value: team.identifier, label: name };
  const label = name === "" ? t("assets.toadie.state.gone") : `${name} (${t("assets.toadie.state.goneShort")})`;
  return { value: GONE_VALUE, label };
}

/**
 * The team of an owner's form. Where Toadie is read, a picker of its teams, whose clearing takes the tie off. Where it is not,
 * a tie that exists is shown with a box that takes it off. Nothing is sent before the form is saved.
 */
export default function OwnerTeamField({
  team,
  choice,
  onChoose,
}: {
  team: Team | null;
  choice: TeamChoice;
  onChoose: (choice: TeamChoice) => void;
}) {
  const { t } = useTranslation();
  const read = useToadieReading()?.enabled === true;
  const searchBox = useRef<HTMLInputElement>(null);
  // Clearing takes the clear button off the page with the pick: the keyboard goes back to the search box.
  const keepFocus = useFocusAfterRemoval(searchBox);
  const tied = team === null ? null : tiedOption(team, t);
  // The first teams also say whether there is a copy to search: nothing found in none is not "no matching team".
  const first = useQuery({ queryKey: [...TEAMS_KEY, ""], queryFn: () => findTeams(""), enabled: read });

  // A pick stays on screen also where reading is switched off meanwhile, so that it can be taken back.
  if (read || choice) {
    return (
      <div>
        <SearchPicker
          label={t("owners.team.label")}
          description={t("owners.team.hint")}
          placeholder={t("owners.team.placeholder")}
          clearLabel={t("owners.team.remove")}
          noMatchLabel={t(first.data?.copyRead === false ? "owners.team.notRead" : "owners.team.noMatch")}
          moreLabel={t("owners.team.more")}
          queryKey={TEAMS_KEY}
          search={findTeams}
          picked={choice === undefined ? tied : choice}
          onPick={(picked) => {
            if (picked === null) keepFocus();
            onChoose(picked);
          }}
          maxLength={TOADIE_SEARCH_MAX}
          inputRef={searchBox}
        />
      </div>
    );
  }
  if (team === null) return null;
  return (
    <Stack gap="xs">
      <div>
        <Text size="sm" fw={500}>
          {t("owners.team.label")}
        </Text>
        <OwnerTeam team={team} />
      </div>
      <Checkbox
        label={t("owners.team.remove")}
        checked={choice === null}
        onChange={(event) => onChoose(event.currentTarget.checked ? null : undefined)}
      />
    </Stack>
  );
}
