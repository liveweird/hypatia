import { useId } from "react";
import { Alert, Button, Stack, Text } from "@mantine/core";
import { IconPlugConnected } from "@tabler/icons-react";
import type { ParseKeys, TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import { SSO_SETTINGS_CHANGED, SsoTooSoonError, type SsoSettings, type SsoTestProblem } from "../api/sso";
import type { SsoTestRound } from "../hooks/useSsoTest";
import { saveErrorMessage } from "../utils/saveError";
import { cookieKeptFrom, originOf } from "../utils/ssoSettings";
import { isUnsureSsoTest, type SsoTestCode } from "../utils/ssoTest";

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

const CODE_LABELS: Record<SsoTestCode, ParseKeys> = {
  ok: "settings.sso.result.codes.ok",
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

/** Whether a test can be started at all: what it signs in with is saved, and there is an address to come back to. */
function testable(settings: SsoSettings): boolean {
  return settings.issuer !== null && settings.clientId !== null && settings.hasClientSecret &&
    !settings.clientSecretUnreadable && settings.redirectUri !== null;
}

/** Whether settings were saved and lack something that a test signs in with. */
function incomplete(settings: SsoSettings): boolean {
  return settings.revision > 0 && (settings.issuer === null || settings.clientId === null || !settings.hasClientSecret);
}

/**
 * How the test sign-in came back. The region is on the card before the settings are read, so that what it comes to say is
 * announced.
 */
export function SsoTestReturn({ settings, round }: { settings: SsoSettings | undefined; round: SsoTestRound }) {
  const { returned, started } = round;
  return <div role="status">{settings && returned && <Returned code={returned} started={started} settings={settings} />}</div>;
}

/** The button of the test sign-in of the card, and why one did not start. */
export default function SsoTestSignIn({ settings, round }: { settings: SsoSettings; round: SsoTestRound }) {
  const { t } = useTranslation();
  const hint = useId();
  // The browser returns to the origin of the redirect address, where a test is recognised by its cookie alone.
  const there = settings.redirectUri === null ? null : originOf(settings.redirectUri);
  const elsewhere = there !== null && there !== window.location.origin ? there : null;
  const lost = elsewhere !== null && cookieKeptFrom(elsewhere, window.location);
  return (
    <>
      {incomplete(settings) && (
        <Text size="sm" c="dimmed">
          {t("settings.sso.test.incomplete")}
        </Text>
      )}
      {testable(settings) && (
        <Stack gap="xs" align="flex-start">
          {elsewhere !== null && (
            <Alert color="orange" variant="light" title={t(lost ? "settings.sso.test.originTitle" : "settings.sso.test.portTitle")}>
              <Text size="sm" style={{ overflowWrap: "anywhere" }}>
                {t(lost ? "settings.sso.test.origin" : "settings.sso.test.port", { here: window.location.origin, there: elsewhere })}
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

/**
 * How the test ended, in words; that it passed is said only where the settings say so. A return that no test of this tab is
 * known to stand behind, a pass too, is only reported: anybody can link to one, and a real one must not be lost where storage is
 * blocked.
 */
function Returned({ code, started, settings }: { code: SsoTestCode; started: boolean; settings: SsoSettings }) {
  const { t } = useTranslation();
  if (!started) {
    return (
      <Outcome color="gray" title={t("settings.sso.result.unknownTitle")}>
        {t("settings.sso.result.unknown")} {reportOf(code, settings, t)} {t("settings.sso.result.cardCounts")}
      </Outcome>
    );
  }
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
  if (isUnsureSsoTest(code)) {
    return (
      <Outcome color="orange" title={t("settings.sso.result.unclearTitle")}>
        {t(CODE_LABELS[code])} {t(settings.tested ? "settings.sso.result.testedAllTheSame" : "settings.sso.result.mayFinish")}
      </Outcome>
    );
  }
  return (
    <Outcome color="red" title={t("settings.sso.result.failedTitle")}>
      {t(CODE_LABELS[code])} {t("settings.sso.result.again")}
    </Outcome>
  );
}

/** What a return reports that nothing here stands behind. A reported pass comes with what the settings say now. */
function reportOf(code: SsoTestCode, settings: SsoSettings, t: TFunction): string {
  if (code !== "ok") return t(CODE_LABELS[code]);
  const now = settings.tested ? "settings.sso.result.passed" : "settings.sso.result.notTested";
  return `${t(CODE_LABELS[code])} ${t(now)}`;
}

function Outcome({ color, title, children }: { color: string; title: string; children: React.ReactNode }) {
  return (
    <Alert color={color} variant="light" role="note" title={title}>
      {children}
    </Alert>
  );
}
