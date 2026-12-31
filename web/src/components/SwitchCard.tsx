import { useState, type ReactNode } from "react";
import { Alert, Badge, Group, Paper, Stack, Switch, Text, Title, type MantineColor } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { isAdmin } from "../api/session";
import { SWITCHES_KEY, setSwitch, type AppSwitchName } from "../api/switches";
import { useSwitch } from "../hooks/useSwitch";
import { isDatabaseBusy, loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import ConfirmActionModal from "./ConfirmActionModal";
import LoadingBlock from "./LoadingBlock";
import TimeAgo from "./TimeAgo";

/** What is asked before a change is saved. */
interface Question {
  title: string;
  message: ReactNode;
  confirmLabel: string;
  failedTitle: string;
  confirmColor?: MantineColor;
}

interface Props {
  name: AppSwitchName;
  title: string;
  description: string;
  switchLabel: string;
  turnedOn: string;
  turnedOff: string;
  /** Where turning it on, or off, asks first; without a question it saves at once. */
  confirmOn?: Question;
  confirmOff?: Question;
  children?: ReactNode;
}

/**
 * One switch of the installation, for an administrator: whether it is on, what it does, who changed it last, and the switch. It
 * saves at once and shows only what the server said: while a save is under way, and after one that failed, the state that was read.
 */
export default function SwitchCard({ name, title, description, switchLabel, turnedOn, turnedOff, confirmOn, confirmOff, children }: Props) {
  const { t } = useTranslation();
  const admin = isAdmin();
  const queryClient = useQueryClient();
  const state = useSwitch(name);
  // The state that is asked about.
  const [asking, setAsking] = useState<boolean | null>(null);
  const save = useMutation({
    mutationFn: (enabled: boolean) => setSwitch(name, enabled),
    // Read again whatever the answer was, and stay pending until that is done: a success is said beside the state it speaks of.
    onSettled: async (_, error, enabled) => {
      // The telemetry panel, which can be open beside this page, shows figures that follow the switches.
      void queryClient.invalidateQueries({ queryKey: ["telemetry", "current"] });
      await queryClient.invalidateQueries({ queryKey: SWITCHES_KEY });
      if (error === null) showSuccessToast(enabled ? turnedOn : turnedOff);
    },
  });
  if (!admin) return null;
  // After a read that failed, what was read earlier may no longer hold.
  const stored = state.isError ? undefined : state.data;
  const failure = save.isError ? failureOf(save.error, t) : null;

  function change(enabled: boolean) {
    if (save.isPending) return;
    if (enabled ? confirmOn : confirmOff) {
      save.reset();
      setAsking(enabled);
    } else {
      save.mutate(enabled);
    }
  }

  return (
    <Paper withBorder radius="md" p="md">
      <Stack gap="sm">
        <Group gap="sm">
          <Title order={3} size="h4">
            {title}
          </Title>
          {stored && (
            <Badge color={stored.enabled ? "teal" : "gray"} size="sm" tt="none" miw="max-content">
              {t(stored.enabled ? "settings.switches.on" : "settings.switches.off")}
            </Badge>
          )}
        </Group>
        <Text size="sm">{description}</Text>
        {state.isPending && <LoadingBlock />}
        {state.isError && (
          <Alert color="red" variant="light" title={t("settings.switches.loadFailed")}>
            {loadErrorMessage(state.error, t)}
          </Alert>
        )}
        {stored && (
          <Switch
            label={switchLabel}
            checked={stored.enabled}
            aria-busy={save.isPending}
            onChange={(event) => change(event.currentTarget.checked)}
          />
        )}
        {failure !== null && asking === null && (
          <Alert color="red" variant="light">
            {failure}
          </Alert>
        )}
        {children}
        {stored && stored.updatedAt !== null && (
          <Text size="sm" c="dimmed">
            {stored.updatedByName === null
              ? t("settings.switches.changed")
              : t("settings.switches.changedBy", { name: stored.updatedByName })}{" "}
            <TimeAgo at={stored.updatedAt} />
          </Text>
        )}
      </Stack>
      {/* One dialog for each, so that a question keeps its words while it closes. */}
      {([[true, confirmOn], [false, confirmOff]] as const).map(
        ([enabled, question]) =>
          question && (
            <ConfirmActionModal
              key={String(enabled)}
              opened={asking === enabled}
              onClose={() => {
                setAsking(null);
                save.reset();
              }}
              title={question.title}
              message={question.message}
              cancelLabel={t("common.action.cancel")}
              confirmLabel={question.confirmLabel}
              confirmColor={question.confirmColor}
              onConfirm={() => save.mutate(enabled, { onSuccess: () => setAsking(null) })}
              loading={save.isPending}
              error={failure === null ? null : { title: question.failedTitle, message: failure }}
            />
          ),
      )}
    </Paper>
  );
}

/** A busy `409` here is somebody else changing this switch, not an import of a database. */
function failureOf(error: unknown, t: TFunction): string {
  if (isDatabaseBusy(error)) return t("settings.switches.busy");
  return saveErrorMessage(error, t, { failedStatus: "common.error.saveFailedStatus", failed: "common.error.saveFailedNetwork" });
}
