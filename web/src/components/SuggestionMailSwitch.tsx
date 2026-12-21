import { Stack, Switch, Text } from "@mantine/core";
import { useId } from "react";
import { useTranslation } from "react-i18next";
import { useSuggestionMail } from "../hooks/useSuggestionMail";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";

/**
 * The person's own switch for the mail about waiting suggestions, at the foot of the Suggestions page: a setting, not an action, so it
 * is quiet. It saves at once and, after a failure, shows what the server holds with the reason beside it. Where the deployment cannot
 * send mail it is off and says so, instead of being offered as if it worked. While the choice is unknown the switch is disabled; while
 * it is saved it only waits (`aria-busy`), so that the focus stays where it is.
 */
export default function SuggestionMailSwitch() {
  const { t } = useTranslation();
  const mail = useSuggestionMail();
  const hintId = useId();
  if (!mail.available) return null;
  return (
    <Stack gap={4}>
      <Switch
        size="sm"
        label={t("suggestions.mail.label")}
        aria-describedby={hintId}
        checked={mail.checked}
        disabled={mail.unknown || (mail.cannotSend && !mail.checked)}
        aria-busy={mail.saving}
        onChange={(event) => {
          if (!mail.saving) mail.set(event.currentTarget.checked);
        }}
      />
      {/* Beside the switch and not its Mantine description, which would become part of its name. */}
      <Text id={hintId} size="xs" c="dimmed">
        {mail.cannotSend ? t("suggestions.mail.unavailable") : t("suggestions.mail.hint")}
      </Text>
      {mail.error !== null && (
        <Text size="xs" c="red" role="alert">
          {saveErrorMessage(mail.error, t, {
            unavailable: "suggestions.mail.unavailable",
            failedStatus: "common.error.saveFailedStatus",
            failed: "common.error.saveFailedNetwork",
          })}
        </Text>
      )}
      {mail.loadError !== null && (
        <Text size="xs" c="red" role="alert">
          {loadErrorMessage(mail.loadError, t)}
        </Text>
      )}
    </Stack>
  );
}
