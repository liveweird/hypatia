import { Badge, Group } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { SyncRun } from "../api/databases";
import { PROBLEM_KEYS, SYNC_STATUS } from "../utils/databaseVocabulary";
import HintedBadge from "./HintedBadge";

/**
 * How an import ended (or that it is still running). A failed one names its problem as a hint that the keyboard and a tap reach too:
 * a tab stop on failed rows only. Where the row has a way to the written reason (the Open button of the import history),
 * `tabStop={false}` leaves the stop out: the hint stays a tooltip and is text for a screen reader. Where the problem is written out
 * next to the badge (`explained`), the badge is plain.
 */
export default function SyncRunBadge({ run, explained = false, tabStop = true }: { run: SyncRun; explained?: boolean; tabStop?: boolean }) {
  const { t } = useTranslation();
  const status = SYNC_STATUS[run.status];
  return (
    <Group gap={4} wrap="nowrap">
      {run.status === "FAILED" && run.problem && !explained ? (
        <HintedBadge size="sm" color={status.color} label={t(status.label)} hint={t(PROBLEM_KEYS[run.problem])} tabStop={tabStop} />
      ) : (
        <Badge size="sm" color={status.color} tt="none">
          {t(status.label)}
        </Badge>
      )}
      {run.status === "SUCCEEDED" && run.summary.sampled && (
        <Badge size="sm" variant="outline" color="orange" tt="none">
          {t("databases.run.sampledBadge")}
        </Badge>
      )}
      {run.preview && (
        <Badge size="sm" variant="outline" color="gray" tt="none">
          {t("databases.preview")}
        </Badge>
      )}
    </Group>
  );
}
