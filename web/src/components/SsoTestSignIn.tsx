import { useId } from "react";
import { Alert, Button, Stack, Text } from "@mantine/core";
import { IconPlugConnected } from "@tabler/icons-react";
import type { ParseKeys, TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import { SSO_SETTINGS_CHANGED, SsoTooSoonError, type SsoSettings, type SsoTestProblem } from "../api/sso";
import type { SsoTestRound } from "../hooks/useSsoTest";
import { saveErrorMessage } from "../utils/saveError";
import { originOf } from "../utils/ssoSettings";
import type { SsoTestCode } from "../utils/ssoTest";

const PROBLEM_LABELS: Record<SsoTestProblem, ParseKeys> = {
  INCOMPLETE: "settings.sso.problem.INCOMPLETE",
  NO_PUBLIC_ADDRESS: "settings.sso.problem.NO_PUBLIC_ADDRESS",
  SECRET_UNREADABLE: "settings.sso.problem.SECRET_UNREADABLE",
  HOST_NOT_ALLOWED: "settings.sso.problem.HOST_NOT_ALLOWED",
  UNREACHABLE: "settings.sso.problem.UNREACHABLE",
  TIMEOUT: "settings.sso.problem.TIMEOUT",
  DISCOVERY_INVALID: "settings.sso.problem.DISCOVERY_INVALID",
  INTERNAL_FAILURE: "settings.sso.problem.INTERNAL_FAILURE",
};

const CODE_LABELS: Record<Exclude<SsoTestCode, "ok">, ParseKeys> = {
  cancelled: "settings.sso.result.codes.cancelled",
  expired: "settings.sso.result.codes.expired",
  provider_error: "settings.sso.result.codes.provider_error",
  token_refused: "settings.sso.result.codes.token_refused",
  token_invalid: "settings.sso.result.codes.token_invalid",
  email_unverified: "settings.sso.result.codes.email_unverified",
  domain_not_admitted: "settings.sso.result.codes.domain_not_admitted",
  unavailable: "settings.sso.result.codes.unavailable",
  not_administrator: "settings.sso.result.codes.not_administrator",
  failed: "settings.sso.result.codes.failed",
  not_returned: "settings.sso.result.codes.not_returned",
};

/** The ends that do not prove that nothing was recorded: a repeat of a passed test, or a return that was never seen. */
const UNSURE: ReadonlyArray<SsoTestCode> = ["expired", "failed", "not_returned"];

/** Whether a test can be started at all: what it signs in with is saved, and there is an address to come back to. */
function testable(settings: SsoSettings): boolean {
  return settings.issuer !== null && settings.clientId !== null && settings.hasClientSecret &&
    !settings.clientSecretUnreadable && settings.redirectUri !== null;
}

/**
 * How the test sign-in came back. The region is on the card before the settings are read, so that what it comes to say is
 * announced.
 */
export function SsoTestReturn({ settings, code }: { settings: SsoSettings | undefined; code: SsoTestCode | null }) {
  return <div role="status">{settings && code && <Returned code={code} settings={settings} />}</div>;
}

/** The button of the test sign-in of the card, and why one did not start. */
export default function SsoTestSignIn({ settings, round }: { settings: SsoSettings; round: SsoTestRound }) {
  const { t } = useTranslation();
  const hint = useId();
  // The browser returns to the origin of the redirect address, where only a test that was started there is recognised.
  const there = settings.redirectUri === null ? null : originOf(settings.redirectUri);
  const elsewhere = there !== null && there !== window.location.origin;
  return (
    <>
      {testable(settings) && (
        <Stack gap="xs" align="flex-start">
          {elsewhere && (
            <Alert color="orange" variant="light" title={t("settings.sso.test.originTitle")}>
              <Text size="sm" style={{ overflowWrap: "anywhere" }}>
                {t("settings.sso.test.origin", { here: window.location.origin, there })}
              </Text>
            </Alert>
          )}
          {/* Not `disabled` while busy: the browser would take the keyboard from the button. */}
          <Button
            variant="default"
            leftSection={<IconPlugConnected size={16} />}
            aria-describedby={hint}
            aria-disabled={round.starting || undefined}
            data-disabled={round.starting || undefined}
            onClick={() => round.start(settings.revision)}
          >
            {t("settings.sso.test.button")}
          </Button>
          <Text id={hint} size="sm" c="dimmed">
            {t("settings.sso.test.hint")}
          </Text>
        </Stack>
      )}
      {round.problem && <NotStarted>{t(PROBLEM_LABELS[round.problem])}</NotStarted>}
      {round.error && <NotStarted>{startErrorMessage(round.error, t)}</NotStarted>}
    </>
  );
}

function NotStarted({ children }: { children: string }) {
  const { t } = useTranslation();
  return (
    <Alert color="red" variant="light" title={t("settings.sso.test.notStartedTitle")}>
      {children}
    </Alert>
  );
}

function startErrorMessage(error: unknown, t: TFunction): string {
  if (error instanceof SsoTooSoonError) return t("settings.sso.test.tooSoon", { count: error.retryAfterSeconds });
  if (error instanceof ApiError && error.type === SSO_SETTINGS_CHANGED) return t("settings.sso.test.changed");
  return saveErrorMessage(error, t, {
    forbidden: "settings.sso.form.permission",
    tooManyRequests: "settings.sso.test.running",
    failedStatus: "common.error.actionFailedStatus",
    failed: "common.error.actionFailed",
  });
}

/** How the test ended, in words; that it passed is said only where the settings say so. */
function Returned({ code, settings }: { code: SsoTestCode; settings: SsoSettings }) {
  const { t } = useTranslation();
  if (code === "ok") {
    return settings.tested ? (
      <Outcome color="teal" title={t("settings.sso.result.passedTitle")}>
        {t("settings.sso.result.passed")}
      </Outcome>
    ) : (
      <Outcome color="orange" title={t("settings.sso.result.unconfirmedTitle")}>
        {t("settings.sso.result.unconfirmed")}
      </Outcome>
    );
  }
  const passedAllTheSame = UNSURE.includes(code) && settings.tested;
  return (
    <Outcome
      color={passedAllTheSame ? "orange" : "red"}
      title={t(passedAllTheSame ? "settings.sso.result.unclearTitle" : "settings.sso.result.failedTitle")}
    >
      {t(CODE_LABELS[code])}{" "}
      {passedAllTheSame ? t("settings.sso.result.testedAllTheSame") : t("settings.sso.result.again")}
    </Outcome>
  );
}

function Outcome({ color, title, children }: { color: string; title: string; children: React.ReactNode }) {
  return (
    <Alert color={color} variant="light" role="note" title={title}>
      {children}
    </Alert>
  );
}
