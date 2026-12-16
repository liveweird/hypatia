import { Badge, Group, Tooltip } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { SyncRun } from "../api/databases";
import { PROBLEM_KEYS, SYNC_STATUS } from "../utils/databaseVocabulary";

/** How an import ended (or that it is still running); a failed one names its problem on hover. */
export default function SyncRunBadge({ run }: { run: SyncRun }) {
  const { t } = useTranslation();
  const status = SYNC_STATUS[run.status];
  const badge = (
    <Badge size="sm" color={status.color} tt="none">
      {t(status.label)}
    </Badge>
  );
  return (
    <Group gap={4} wrap="nowrap">
      {run.status === "FAILED" && run.problem ? <Tooltip label={t(PROBLEM_KEYS[run.problem])}>{badge}</Tooltip> : badge}
      {run.preview && (
        <Badge size="sm" variant="outline" color="gray" tt="none">
          {t("databases.preview")}
        </Badge>
      )}
    </Group>
  );
}
