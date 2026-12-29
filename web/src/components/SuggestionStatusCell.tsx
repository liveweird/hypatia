import { Group, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { Suggestion, SuggestionStatus } from "../api/suggestions";
import HintedBadge from "./HintedBadge";
import LabelledText from "./LabelledText";
import RawText from "./RawText";
import SuggestionConditionBadge from "./SuggestionConditionBadge";
import TimeAgo from "./TimeAgo";

/** The reason a person gave for rejecting, worded the same wherever it is shown; none given says so. */
function Reason({ reason }: { reason: string | null }) {
  const { t } = useTranslation();
  if (!reason) {
    return (
      <Text size="xs" c="dimmed">
        {t("suggestions.decision.noReason")}
      </Text>
    );
  }
  return (
    <LabelledText label={t("suggestions.decision.reason")}>
      <RawText text={reason} size="xs" miw={0} />
    </LabelledText>
  );
}

/** For a waiting suggestion, whether it could be approved now, and what a person said earlier about the same content. */
function Waiting({ suggestion }: { suggestion: Suggestion }) {
  const { t } = useTranslation();
  const { condition, earlierRejection } = suggestion;
  return (
    <Stack gap={4} align="flex-start">
      {condition && <SuggestionConditionBadge condition={condition} kind={suggestion.kind} />}
      {earlierRejection && (
        <Stack gap={2} align="flex-start">
          <Text size="xs">
            {t("suggestions.earlier.label", { name: earlierRejection.rejectedByName })} <TimeAgo at={earlierRejection.rejectedAt} size="xs" />
          </Text>
          <Reason reason={earlierRejection.reason} />
        </Stack>
      )}
    </Stack>
  );
}

/** For a decided suggestion, how it was decided: who, when, with what reason, and whether the approver changed the value first. */
function Decided({ suggestion, status }: { suggestion: Suggestion; status: Exclude<SuggestionStatus, "PENDING"> }) {
  const { t } = useTranslation();
  const { decidedByName, decidedAt, reason, edited } = suggestion;
  return (
    <Stack gap={4} align="flex-start">
      <Group gap={6}>
        <HintedBadge
          color={status === "APPROVED" ? "teal" : "gray"}
          variant={status === "OBSOLETE" ? "outline" : undefined}
          label={t(`suggestions.status.${status}`)}
          hint={t(`suggestions.statusHint.${status}`)}
        />
        {edited && <HintedBadge color="gray" variant="outline" label={t("suggestions.decision.edited")} hint={t("suggestions.decision.editedHint")} />}
      </Group>
      {decidedByName && decidedAt !== null && (
        <Text size="xs">
          {decidedByName}, <TimeAgo at={decidedAt} size="xs" />
        </Text>
      )}
      {status === "REJECTED" && <Reason reason={reason} />}
    </Stack>
  );
}

/** The last cell of a suggestion's row: its condition while it waits, how it was decided afterwards. */
export default function SuggestionStatusCell({ suggestion }: { suggestion: Suggestion }) {
  return suggestion.status === "PENDING" ? <Waiting suggestion={suggestion} /> : <Decided suggestion={suggestion} status={suggestion.status} />;
}
