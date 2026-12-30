import { Group, TagsInput, Text } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { TOADIE_RELATIONS_KEY, listToadieRelations } from "../api/toadie";
import { TOADIE_RELATION_NAME_MAX, TOADIE_USAGE_RELATIONS_MAX } from "../utils/limits";
import { isRelationName, type judgeConnection } from "../utils/toadieConnection";
import MarkedName from "./MarkedName";

/**
 * The relations of Toadie that mean use, as tags: any name may be typed, and those of the server's copy are offered with how often
 * each occurs. They are only offered: without them, or where they cannot be read, the field works the same.
 */
export default function ToadieRelationsField({
  value,
  problem,
  refused,
  onChange,
}: {
  value: string[];
  problem: ReturnType<typeof judgeConnection>["relationsProblem"];
  refused: boolean;
  onChange: (value: string[]) => void;
}) {
  const { t } = useTranslation();
  // The form is mounted anew per opening, and each asks again.
  const relations = useQuery({ queryKey: TOADIE_RELATIONS_KEY, queryFn: listToadieRelations, gcTime: 0 });
  // A name that could not be saved is not offered, nor one that is chosen already, compared as the server compares.
  const offered = (relations.data?.items ?? []).filter((item) => isRelationName(item.relation) && !value.includes(item.relation));
  // Mantine leaves out an option whose value is a chosen name in any case, which would hide `Uses` once `uses` is chosen. So the value
  // offered is the name with a mark no name can have (a space is refused), and what is picked is turned back into the name.
  const byOption = new Map(offered.map((item) => [`${item.relation} ·`, item]));
  const nameOf = (option: string) => byOption.get(option)?.relation ?? option;
  const error = errorOf(problem, refused);

  return (
    <TagsInput
      label={t("assets.toadie.connection.relations")}
      description={t("assets.toadie.connection.relationsHint")}
      data={[...byOption].map(([option, item]) => ({ value: option, label: item.relation }))}
      value={value}
      onChange={(names) => onChange(names.map(nameOf))}
      // As the server compares them: `uses` and `Uses` are two names.
      isDuplicate={(name, chosen) => chosen.includes(nameOf(name))}
      renderOption={({ option }) => <RelationOption name={nameOf(String(option.value))} count={byOption.get(String(option.value))?.count ?? 0} />}
      // Upwards: the list stays open while names are picked, and below the field it would cover the dialog's buttons.
      comboboxProps={{ position: "top" }}
      autoComplete="off"
      spellCheck={false}
      error={error && t(error, { max: TOADIE_USAGE_RELATIONS_MAX, length: TOADIE_RELATION_NAME_MAX })}
    />
  );
}

function errorOf(problem: ReturnType<typeof judgeConnection>["relationsProblem"], refused: boolean): ParseKeys | null {
  if (problem === "name") return "assets.toadie.connection.relationName";
  if (problem === "tooMany") return "assets.toadie.connection.relationsTooMany";
  return refused ? "assets.toadie.connection.refused.usageRelations" : null;
}

function RelationOption({ name, count }: { name: string; count: number }) {
  const { t } = useTranslation();
  return (
    <Group justify="space-between" gap="sm" wrap="nowrap" w="100%">
      <Text size="sm" style={{ overflowWrap: "anywhere", minWidth: 0 }}>
        <MarkedName text={name} />
      </Text>{" "}
      <Text size="xs" c="dimmed" style={{ whiteSpace: "nowrap" }}>
        {t("assets.toadie.connection.relationCount", { count })}
      </Text>
    </Group>
  );
}
