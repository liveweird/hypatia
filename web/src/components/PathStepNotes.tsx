import { Stack, Text } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { listAssetLinks } from "../api/assets";
import type { LineagePathLevel } from "../api/lineage";
import { endPath, stepNotes, type PathStepRow } from "../utils/lineagePaths";
import RawText from "./RawText";

/** How many notes of one step are written out; the picture has the others. */
const STEP_NOTES = 5;

function Notes({ step, level }: { step: PathStepRow; level: LineagePathLevel }) {
  const { t } = useTranslation();
  // The links of the step's result, as its own page reads them: for a table also those of its columns. Kept for a minute, so
  // that closing a row and opening it again does not ask again; a change made here refreshes it through the `assets` prefix.
  const links = useQuery({ queryKey: ["assets", "links", step.to.id], queryFn: () => listAssetLinks(step.to.id), staleTime: 60_000 });
  if (!links.data) {
    return links.isError ? (
      <Text size="xs" c="dimmed">
        {t("lineage.paths.notesFailed")}
      </Text>
    ) : null;
  }
  const notes = stepNotes(links.data.items, step, level === "TABLE");
  const more = notes.length - STEP_NOTES;
  return (
    <Stack gap={4} mt={4}>
      {notes.slice(0, STEP_NOTES).map((link) => (
        <div key={link.id}>
          <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
            {t("lineage.paths.note", { from: link.target.name, to: link.source.name })}
          </Text>
          <RawText text={link.note} size="xs" />
        </div>
      ))}
      {more > 0 && <Text size="xs">{t("lineage.paths.notesMore", { count: more })}</Text>}
      {links.data.truncated ? (
        // Not "no note": one may be among the links that were not read.
        <Text size="xs">{t("lineage.paths.notesPartial", { name: endPath(step.to) })}</Text>
      ) : (
        notes.length === 0 && (
          <Text size="xs" c="dimmed">
            {t("lineage.line.noNote")}
          </Text>
        )
      )}
    </Stack>
  );
}

/**
 * What the links behind a step of a path have written on them, read while the step is on screen. Only a person or an agent writes
 * a note: a link that the database declares has none (an import writes none and nobody can edit it), so a step of the database
 * alone asks nothing and says nothing.
 */
export default function PathStepNotes({ step, level }: { step: PathStepRow; level: LineagePathLevel }) {
  const entered = step.facts.provenances.some((provenance) => provenance !== "DATABASE");
  return entered ? <Notes step={step} level={level} /> : null;
}
