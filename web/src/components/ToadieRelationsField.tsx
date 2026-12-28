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
  const counts = new Map(offered.map((item) => [item.relation, item.count]));
  const error = errorOf(problem, refused);

  return (
    <TagsInput
      label={t("assets.toadie.connection.relations")}
      description={t("assets.toadie.connection.relationsHint")}
      // Mantine leaves out an option whose LABEL is a chosen name in any case, which would hide `Uses` once `uses` is chosen. A
      // label with a space in it is no chosen name; it is searched and never shown (`renderOption`, and a tag shows its value).
      data={offered.map((item) => ({ value: item.relation, label: `${item.relation} ·` }))}
      value={value}
      onChange={onChange}
      // As the server compares them: `uses` and `Uses` are two names.
      isDuplicate={(name, chosen) => chosen.includes(name)}
      renderOption={({ option }) => <RelationOption name={String(option.value)} count={counts.get(String(option.value)) ?? 0} />}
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
