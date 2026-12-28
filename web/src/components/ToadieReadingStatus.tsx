import { useRef, useState } from "react";
import { Alert, Button, Divider, Group, Stack, Text } from "@mantine/core";
import { IconCheck, IconRefresh } from "@tabler/icons-react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import { isAdmin } from "../api/session";
import {
  TOADIE_CONNECTION_KEY,
  TOADIE_CONNECTION_UNUSABLE,
  TOADIE_KEY,
  TOADIE_NOT_ENABLED,
  ToadieTooSoonError,
  refreshToadie,
  type ToadieAcceptance,
  type ToadieReading,
  type ToadieSettings,
} from "../api/toadie";
import { useFocusAfterRemoval } from "../hooks/useFocusAfterRemoval";
import { useReturnFocus } from "../hooks/useReturnFocus";
import { useFollowReading, useToadieReading } from "../hooks/useToadieReading";
import { formatDateTime } from "../utils/relativeTime";
import { saveErrorMessage } from "../utils/saveError";
import { TOADIE_HOLD_LABELS, TOADIE_PROBLEM_LABELS } from "../utils/toadieProblems";
import ConfirmActionModal from "./ConfirmActionModal";

/**
 * The state of reading Toadie as it closes a card or a page. Nothing at all while reading Toadie is switched off. The same state
 * stands on the card of the connection (`ToadieConnectionCard`).
 */
export default function ToadieReadingStatus() {
  const reading = useToadieReading();
  if (!reading?.enabled) return null;
  return (
    <Stack gap="xs">
      <Divider />
      <ReadingStatus reading={reading} />
    </Stack>
  );
}

/** A refused "read now" or accept, in words; the server's own are never shown. */
function askingError(error: unknown, t: TFunction): string {
  if (error instanceof ToadieTooSoonError) return t("assets.toadie.reading.tooSoon", { count: error.retryAfterSeconds });
  if (error instanceof ApiError && error.type === TOADIE_NOT_ENABLED) return t("assets.toadie.reading.off");
  if (error instanceof ApiError && error.type === TOADIE_CONNECTION_UNUSABLE) return t("assets.toadie.reading.unusable");
  return saveErrorMessage(error, t, {
    conflict: "assets.toadie.reading.changed",
    failedStatus: "common.error.actionFailedStatus",
    failed: "common.error.actionFailed",
  });
}

const isConflict = (error: unknown) => error instanceof ApiError && error.status === 409;

/**
 * How the server's reading of Toadie goes: how old its copy is, why the last attempt failed, a reading that runs and one that waits
 * for an administrator, with the administrator's two buttons.
 */
export function ReadingStatus({ reading }: { reading: ToadieReading }) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const admin = isAdmin();
  const region = useRef<HTMLDivElement>(null);
  // The hold and the connection that were on screen when the dialog opened: that is what is accepted, whatever has happened since.
  const [seen, setSeen] = useState<ToadieAcceptance | null>(null);
  // A button that a new state takes away (a reading found a hold, or a hold went) hands the keyboard to the state itself.
  const keepFocus = useFocusAfterRemoval(region, seen !== null);
  const dialogFocus = useReturnFocus();

  async function show(settings: ToadieSettings) {
    // A poll that is under way was answered before this reading started: it must not take "running" back.
    await queryClient.cancelQueries({ queryKey: TOADIE_KEY });
    queryClient.setQueryData(TOADIE_KEY, settings);
  }
  async function readAgain(error: unknown) {
    if (!isConflict(error)) return;
    // Switched off or saved meanwhile: the connection says so too.
    await Promise.all([TOADIE_KEY, TOADIE_CONNECTION_KEY].map((queryKey) => queryClient.invalidateQueries({ queryKey })));
  }
  const readNow = useMutation({ mutationFn: () => refreshToadie(), onSuccess: show, onError: readAgain });
  const accept = useMutation({
    mutationFn: (accepted: ToadieAcceptance) => refreshToadie(accepted),
    onSuccess: async (settings) => {
      await show(settings);
      closeDialog();
    },
    onError: readAgain,
  });

  function closeDialog() {
    setSeen(null);
    dialogFocus.restore(() => region.current);
  }

  const { running, problem, heldBack, lastSuccessAt, connectionRevision } = reading;
  useFollowReading(lastSuccessAt);
  const busy = running || readNow.isPending;
  // While a reading runs the last failure is about the one before; hiding it until then also has it announced when it fails again.
  const failure = !running && problem && problem !== heldBack ? problem : null;

  return (
    <div ref={region} tabIndex={-1} role="group" aria-label={t("assets.toadie.reading.label")}>
      <Stack gap="xs" align="flex-start">
        {/* Said politely as it changes; the buttons stay outside, so that only the state is read. */}
        <div role="status">
          <Stack gap={4}>
            <Text size="sm" c="dimmed">
              {lastSuccessAt === null
                ? t("assets.toadie.reading.never")
                : t("assets.toadie.reading.asOf", { time: formatDateTime(lastSuccessAt, i18n.language) })}
            </Text>
            {running && (
              <Text size="sm" c="dimmed">
                {t("assets.toadie.reading.running")}
              </Text>
            )}
            {failure && (
              <Text size="sm">
                {t("assets.toadie.reading.failed")} {t(TOADIE_PROBLEM_LABELS[failure])}
                {lastSuccessAt !== null && ` ${t("assets.toadie.reading.kept")}`}
              </Text>
            )}
            {heldBack && (
              <Alert color="orange" variant="light" role="note" title={t("assets.toadie.reading.heldTitle")}>
                {t(TOADIE_HOLD_LABELS[heldBack])}
              </Alert>
            )}
          </Stack>
        </div>
        {admin && (
          <Group gap="sm">
            {/* Not `disabled` while busy: the browser would take the keyboard from the button. */}
            {!heldBack && (
              <Button
                size="xs"
                variant="default"
                leftSection={<IconRefresh size={14} />}
                aria-disabled={busy || undefined}
                data-disabled={busy || undefined}
                onClick={() => {
                  if (busy) return;
                  keepFocus();
                  readNow.mutate();
                }}
              >
                {t("assets.toadie.reading.readNow")}
              </Button>
            )}
            {heldBack && (
              <Button
                size="xs"
                variant="default"
                leftSection={<IconCheck size={14} />}
                aria-disabled={running || undefined}
                data-disabled={running || undefined}
                onClick={() => {
                  if (running) return;
                  keepFocus();
                  dialogFocus.remember();
                  accept.reset();
                  setSeen({ accept: heldBack, connectionRevision });
                }}
              >
                {t("assets.toadie.reading.accept")}
              </Button>
            )}
          </Group>
        )}
        {readNow.isError && !heldBack && (
          <Alert color="red" variant="light" title={t("assets.toadie.reading.readFailed")}>
            {askingError(readNow.error, t)}
          </Alert>
        )}
      </Stack>

      {admin && (
        <ConfirmActionModal
          opened={seen !== null}
          onClose={closeDialog}
          title={t("assets.toadie.reading.acceptTitle")}
          message={t("assets.toadie.reading.acceptBody")}
          cancelLabel={t("common.action.cancel")}
          confirmLabel={t("assets.toadie.reading.acceptConfirm")}
          onConfirm={() => {
            if (seen) accept.mutate(seen);
          }}
          loading={accept.isPending}
          confirmDisabled={isConflict(accept.error)}
          error={
            accept.isError ? { title: t("assets.toadie.reading.acceptFailed"), message: askingError(accept.error, t) } : null
          }
        />
      )}
    </div>
  );
}
