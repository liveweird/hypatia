import { useEffect, useId, useRef, useState } from "react";
import { Stack, Switch, Text } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import type { ParseKeys, TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { LOGIN_OPTIONS_KEY } from "../api/auth";
import { ApiError } from "../api/http";
import {
  SSO_NEEDS_PASSWORD_ADMINISTRATOR,
  SSO_NOT_TESTED,
  SSO_SETTINGS_CHANGED,
  SSO_SETTINGS_KEY,
  saveSsoSettings,
  type SsoSettings,
} from "../api/sso";
import { isDatabaseBusy, saveErrorMessage } from "../utils/saveError";
import { admitsEveryone, inUseForbidden, ssoSwitchRequest } from "../utils/ssoSettings";
import { showSuccessToast } from "../utils/toast";
import ConfirmActionModal from "./ConfirmActionModal";

/** Why it cannot be switched on as things are, which the server would answer with a `409`; null where it can. */
function blockedBy(settings: SsoSettings): ParseKeys | null {
  if (settings.enabled) return null;
  if (settings.inUse === null || settings.inUse.unreadable) return "settings.sso.switch.needsTest";
  if (inUseForbidden(settings)) return "settings.sso.switch.needsUsable";
  return settings.passwordAdministrators === 0 ? "settings.sso.switch.needsAdministrator" : null;
}

/** The refusals of a switch, by their problem type: each would be answered the same again, or without the person having looked. */
const REFUSALS: Record<string, ParseKeys> = {
  [SSO_SETTINGS_CHANGED]: "settings.sso.switch.changed",
  [SSO_NOT_TESTED]: "settings.sso.switch.needsTest",
  [SSO_NEEDS_PASSWORD_ADMINISTRATOR]: "settings.sso.switch.needsAdministrator",
};

const refusalOf = (error: unknown): ParseKeys | null =>
  error instanceof ApiError && error.status === 409 ? (REFUSALS[error.type ?? ""] ?? null) : null;

function failureOf(error: unknown, t: TFunction): string {
  const refusal = refusalOf(error);
  if (refusal !== null) return t(refusal);
  // A save waits for another save, not for an import.
  if (isDatabaseBusy(error)) return t("settings.sso.form.busy");
  return saveErrorMessage(error, t, {
    forbidden: "settings.sso.form.permission",
    failedStatus: "common.error.saveFailedStatus",
    failed: "common.error.saveFailedNetwork",
  });
}

/** The switch of single sign-on. It always asks first, and says who could be kept out. */
export default function SsoSwitch({ settings, onAsk }: { settings: SsoSettings; onAsk: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  // The state that is asked about.
  const [asking, setAsking] = useState<boolean | null>(null);
  // The settings as they were shown when the question opened. What is switched is what was looked at: a save made meanwhile has
  // another revision and is refused. The read that the question starts is for its counts only.
  const [shown, setShown] = useState(settings);
  const save = useMutation({
    mutationFn: (enabled: boolean) => saveSsoSettings(ssoSwitchRequest(shown, enabled)),
    onSuccess: async (saved, enabled) => {
      // An answer that is under way was given before the save: it must not take the settings back.
      await queryClient.cancelQueries({ queryKey: SSO_SETTINGS_KEY });
      queryClient.setQueryData(SSO_SETTINGS_KEY, saved);
      setAsking(null);
      showSuccessToast(t(enabled ? "settings.sso.switch.turnedOn" : "settings.sso.switch.turnedOff"));
      // The button of the sign-in page is part of the public options.
      await queryClient.invalidateQueries({ queryKey: LOGIN_OPTIONS_KEY });
    },
    onError: () => queryClient.invalidateQueries({ queryKey: SSO_SETTINGS_KEY }),
  });
  const blocked = blockedBy(settings);
  const why = useId();
  const reason = useRef<HTMLParagraphElement>(null);
  const { data: saved, reset } = save;
  useEffect(() => {
    // A disabled switch takes no focus back from the dialog, so the keyboard goes to the reason.
    if (asking !== null || blocked === null || saved === undefined || blockedBy(saved) === null) return;
    reason.current?.focus();
    reset();
  }, [asking, blocked, saved, reset]);
  const close = () => {
    setAsking(null);
    save.reset();
  };

  return (
    <>
      <Stack gap={4}>
        {/* Not the switch's own `description`, which would become part of its name. */}
        <Switch
          label={t("settings.sso.switch.label")}
          aria-describedby={blocked === null ? undefined : why}
          checked={settings.enabled}
          disabled={blocked !== null}
          onChange={(event) => {
            onAsk();
            save.reset();
            setShown(settings);
            // The counts in the question are read anew.
            void queryClient.invalidateQueries({ queryKey: SSO_SETTINGS_KEY });
            setAsking(event.currentTarget.checked);
          }}
        />
        {blocked !== null && (
          <Text id={why} ref={reason} tabIndex={-1} size="sm" c="dimmed">
            {t(blocked)}
          </Text>
        )}
      </Stack>
      {/* One dialog for each, so that a question keeps its words while it closes. */}
      {([true, false] as const).map((enabled) => (
        <ConfirmActionModal
          key={String(enabled)}
          opened={asking === enabled}
          onClose={close}
          title={t(enabled ? "settings.sso.switch.confirmOn.title" : "settings.sso.switch.confirmOff.title")}
          message={enabled ? <WhatStarts shown={shown} counts={settings} /> : <WhatStops counts={settings} />}
          cancelLabel={t("common.action.cancel")}
          confirmLabel={t(enabled ? "settings.sso.switch.confirmOn.action" : "settings.sso.switch.confirmOff.action")}
          confirmColor={enabled ? "hypatia" : "red"}
          onConfirm={() => save.mutate(enabled)}
          loading={save.isPending}
          confirmDisabled={refusalOf(save.error) !== null}
          error={
            save.isError
              ? {
                  title: t(enabled ? "settings.sso.switch.confirmOn.failed" : "settings.sso.switch.confirmOff.failed"),
                  message: failureOf(save.error, t),
                }
              : null
          }
        />
      ))}
    </>
  );
}

function WhatStarts({ shown, counts }: { shown: SsoSettings; counts: SsoSettings }) {
  const { t } = useTranslation();
  return (
    <>
      <Text component="span" display="block">
        {t("settings.sso.switch.confirmOn.message", { label: shown.label })}
      </Text>
      {admitsEveryone(shown) && (
        <Text component="span" display="block" fw={600}>
          {t("settings.sso.switch.confirmOn.everyone")}
        </Text>
      )}
      <Text component="span" display="block">
        {t("settings.sso.switch.confirmOn.administrators", { count: counts.passwordAdministrators })}
      </Text>
      {!shown.tested && (
        <Text component="span" display="block">
          {t("settings.sso.switch.confirmOn.tested")}
        </Text>
      )}
    </>
  );
}

function WhatStops({ counts }: { counts: SsoSettings }) {
  const { t } = useTranslation();
  return (
    <>
      <Text component="span" display="block">
        {t("settings.sso.switch.confirmOff.message")}
      </Text>
      <Text component="span" display="block">
        {t("settings.sso.switch.confirmOff.passwordless", { count: counts.passwordlessAccounts })}
      </Text>
    </>
  );
}
