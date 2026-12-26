import { useRef, useState, type RefObject } from "react";
import { Alert, Anchor, Button, Group, Stack, Text } from "@mantine/core";
import { IconAlertTriangle } from "@tabler/icons-react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import type { ParseKeys, TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { ApiError } from "../api/http";
import { getLineageExemption } from "../api/lineageChecks";
import type { components } from "../api/schema";
import type { DecisionFailures } from "../hooks/useDecisionFailure";
import { useFocusAfterFailure } from "../hooks/useFocusAfterRemoval";
import { useCreateLineageExemption, useTakeBackLineageExemption } from "../hooks/useLineageExemptions";
import { useModalTarget } from "../hooks/useModalTarget";
import { useResultMark } from "../hooks/useResultMark";
import { invalidateAfterAssetChange } from "../utils/assetInvalidation";
import { WRAPPING_BUTTON } from "../utils/layout";
import { ASSET_CLASSIFICATIONS_MAX } from "../utils/limits";
import { markStroke, type ClassificationMarks } from "../utils/lineageColours";
import type { ColumnPair } from "../utils/lineageGraph";
import { saveErrorMessage } from "../utils/saveError";
import ConfirmActionModal from "./ConfirmActionModal";
import LineageExemptionModal from "./LineageExemptionModal";
import LoadingBlock from "./LoadingBlock";
import TimeAgo from "./TimeAgo";

type ClassificationRef = components["schemas"]["ClassificationRef"];

const WRAP = { overflowWrap: "anywhere" } as const;

/** Each of the three decisions, by what the server can refuse it for. */
const REFUSALS = {
  mark: { notFound: "lineage.checks.markGone" },
  exempt: { notFound: "lineage.checks.exemptGone", conflict: "lineage.checks.exemptStale", invalid: "lineage.checks.exemptInvalid" },
  takeBack: { notFound: "lineage.checks.takeBackGone" },
} satisfies Record<string, { notFound: ParseKeys; conflict?: ParseKeys; invalid?: ParseKeys }>;

function refusal(error: unknown, t: TFunction, decision: keyof typeof REFUSALS): string {
  // The one refusal that names a number: the most classifications an asset holds.
  if (decision === "mark" && error instanceof ApiError && error.status === 400) {
    return t("lineage.checks.markInvalid", { max: ASSET_CLASSIFICATIONS_MAX });
  }
  return saveErrorMessage(error, t, {
    ...REFUSALS[decision],
    failedStatus: "common.error.saveFailedStatus",
    failed: "common.error.saveFailedNetwork",
  });
}

/**
 * The two answers to a result to check: the one press that puts the classification on it, and the way to say that it does not need
 * it. Neither can be given while the other is under way.
 */
function CheckAnswers({
  resultId,
  to,
  classification,
  saving,
  opener,
  onPress,
  onMarked,
  onFailure,
  onLacks,
}: {
  resultId: number;
  to: string;
  classification: ClassificationRef;
  /** That the result does not need it is being saved. */
  saving: boolean;
  opener: RefObject<HTMLButtonElement | null>;
  onPress: () => void;
  onMarked: () => void;
  onFailure: (error: unknown) => void;
  onLacks: () => void;
}) {
  const { t } = useTranslation();
  const mark = useResultMark(onMarked, onFailure);
  const button = useRef<HTMLButtonElement>(null);
  useFocusAfterFailure(mark.isError, () => button.current);
  return (
    <>
      <Button
        ref={button}
        size="compact-xs"
        loading={mark.isPending}
        disabled={saving}
        styles={WRAPPING_BUTTON}
        onClick={() => {
          onPress();
          mark.mutate({ resultId, classificationId: classification.id });
        }}
      >
        {t("lineage.checks.mark", { to, name: classification.name })}
      </Button>
      <Button ref={opener} size="compact-xs" variant="default" disabled={mark.isPending} styles={WRAPPING_BUTTON} onClick={onLacks}>
        {t("lineage.checks.lacks", { name: classification.name })}
      </Button>
    </>
  );
}

const isGone = (error: unknown) => error instanceof ApiError && error.status === 404;

/**
 * Who decided and why, read when a decided pair is opened. The reason is what a person typed: plain text, never Markdown. Where
 * the decision is no longer there, the lineage that still says it is read again, and [onGone] is told first.
 */
function ExemptionFacts({ id, onGone }: { id: number; onGone: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  // A decision is never changed, only taken back, which the lineage answer says: nothing has to refresh this.
  const facts = useQuery({
    queryKey: ["lineageExemption", id],
    queryFn: async () => {
      try {
        return await getLineageExemption(id);
      } catch (error) {
        if (isGone(error)) {
          onGone();
          void invalidateAfterAssetChange(queryClient);
        }
        throw error;
      }
    },
    staleTime: 60_000,
  });
  if (facts.isPending) return <LoadingBlock py={0} size="xs" />;
  if (facts.isError) {
    return isGone(facts.error) ? (
      <Text size="xs" role="status">
        {t("lineage.checks.decisionGone")}
      </Text>
    ) : (
      <Alert color="red" variant="light" p="xs">
        {t("lineage.checks.factsFailed")}
      </Alert>
    );
  }
  const { note, createdAt, createdByName } = facts.data;
  return (
    <Stack gap={4}>
      <Text size="xs" style={WRAP}>
        {t("lineage.checks.decidedBy")}: {createdByName}
        {createdByName ? ", " : ""}
        <TimeAgo at={createdAt} size="xs" />
      </Text>
      {note ? (
        <Text size="xs" style={{ whiteSpace: "pre-wrap", ...WRAP }}>
          {t("lineage.checks.reason")}: {note}
        </Text>
      ) : (
        <Text size="xs" c="dimmed">
          {t("lineage.checks.noReason")}
        </Text>
      )}
    </Stack>
  );
}

/**
 * What is said, and can be done, about one pair of columns for the classification drawn: where the result is one to check, the
 * warning with the press that marks it, the dialog that says it does not need it and the way to its page; where somebody has said
 * that, who and why, with the way to take it back. The dialogs and what failed stay here also after reading the answer again has
 * taken their buttons away.
 */
export default function LineageDecision({
  pair,
  from,
  to,
  marks,
  failures,
  onPress,
  panel,
}: {
  pair: ColumnPair;
  from: string;
  to: string;
  marks: ClassificationMarks | null;
  failures: DecisionFailures;
  /** As a button is pressed that the answer takes away. */
  onPress: () => void;
  /** The panel this stands in, which takes the keyboard when what had it has gone. */
  panel: RefObject<HTMLElement | null>;
}) {
  const { t } = useTranslation();
  const classification = marks?.classification ?? null;
  const toCheck = classification !== null && marks?.checkedPairs.has(pair.id) === true;
  const exemptionId = classification === null ? undefined : marks?.exempt.get(pair.id);
  const toPanel = () => panel.current?.focus();
  const report = (error: unknown, classificationId: number, decision: keyof typeof REFUSALS) =>
    failures.report({ pairId: pair.id, classificationId, to, message: refusal(error, t, decision) });
  const settle = (classificationId: number) => failures.clear({ pairId: pair.id, classificationId });

  const dialog = useModalTarget<ClassificationRef>();
  const save = useCreateLineageExemption(
    ({ classificationId }) => settle(classificationId),
    (error, { classificationId }) => report(error, classificationId, "exempt"),
  );
  const lacks = useRef<HTMLButtonElement>(null);
  const closeDialog = () => {
    dialog.close();
    // What the dialog said has been read there. A mark that failed meanwhile has not.
    if (save.isError && dialog.target) settle(dialog.target.id);
    if (!lacks.current) toPanel();
  };

  const takeBack = useTakeBackLineageExemption(
    ({ classificationId }) => {
      settle(classificationId);
      toPanel();
    },
    (error, { classificationId }) => report(error, classificationId, "takeBack"),
  );
  // The name of what is asked about: the answer read after a refusal may no longer have it, or the picture may draw another.
  const [takenBackName, setTakenBackName] = useState("");
  const takeBackButton = useRef<HTMLButtonElement>(null);
  const closeTakeBack = () => {
    if (takeBack.mutation.isPending) return;
    if (takeBack.mutation.isError && takeBack.target) settle(takeBack.target.classificationId);
    takeBack.cancelDelete();
    if (!takeBackButton.current) toPanel();
  };

  const said = failures.inPanelOf(pair.id);
  const asked = dialog.opened || takeBack.opened;
  return (
    <>
      {toCheck && (
        <>
          <Group gap={6} wrap="nowrap" align="flex-start">
            <IconAlertTriangle size={14} aria-hidden="true" style={{ color: markStroke("orange"), flexShrink: 0 }} />
            <Text size="xs" style={WRAP}>
              {t("lineage.checks.pair", { from, to, name: classification.name })}
            </Text>
          </Group>
          {/* A request under way is about this result and this classification, and goes with another. */}
          <CheckAnswers
            key={classification.id}
            resultId={pair.toId}
            to={to}
            classification={classification}
            saving={save.isPending}
            opener={lacks}
            onPress={() => {
              settle(classification.id);
              onPress();
            }}
            onMarked={() => settle(classification.id)}
            onFailure={(error) => report(error, classification.id, "mark")}
            onLacks={() => {
              save.reset();
              dialog.open(classification);
            }}
          />
          <Anchor component={RouterLink} to={`/assets/${pair.toId}`} size="xs" style={WRAP}>
            {t("lineage.checks.open", { name: to })}
          </Anchor>
        </>
      )}
      {classification !== null && exemptionId !== undefined && (
        <>
          <Text size="xs" style={WRAP}>
            {t("lineage.checks.decided", { from, to, name: classification.name })}
          </Text>
          <ExemptionFacts id={exemptionId} onGone={onPress} />
          <Button
            ref={takeBackButton}
            size="compact-xs"
            variant="default"
            onClick={() => {
              setTakenBackName(classification.name);
              takeBack.requestDelete({ id: exemptionId, classificationId: classification.id });
            }}
          >
            {t("lineage.checks.takeBack")}
          </Button>
        </>
      )}
      {said && !asked && (
        <Alert color="red" variant="light" p="xs">
          {said.message}
        </Alert>
      )}
      <LineageExemptionModal
        opened={dialog.opened}
        classification={dialog.target}
        fromId={pair.fromId}
        toId={pair.toId}
        from={from}
        to={to}
        save={save}
        errorMessage={(error) => refusal(error, t, "exempt")}
        onClose={closeDialog}
        onDone={() => {
          dialog.close();
          toPanel();
        }}
      />
      <ConfirmActionModal
        opened={takeBack.opened}
        onClose={closeTakeBack}
        title={t("lineage.checks.takeBackTitle")}
        message={t("lineage.checks.takeBackBody", { to, name: takenBackName })}
        cancelLabel={t("common.action.cancel")}
        confirmLabel={t("lineage.checks.takeBack")}
        onConfirm={takeBack.confirmDelete}
        loading={takeBack.mutation.isPending}
        // A decision that is gone cannot be taken back a second time either.
        confirmDisabled={isGone(takeBack.mutation.error)}
        error={
          takeBack.mutation.isError
            ? { title: t("lineage.checks.takeBackFailed"), message: refusal(takeBack.mutation.error, t, "takeBack") }
            : null
        }
      />
    </>
  );
}
