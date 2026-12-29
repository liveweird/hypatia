import { useIsMutating, useMutation, useMutationState, useQueryClient, type QueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { ApiError, ownsCurrentSession, sessionBoundary } from "../api/http";
import { OWNER_QUESTION_CHANGED, answerOwnerQuestion, type OwnerAnswer, type OwnerQuestionPair } from "../api/ownerQuestions";
import { invalidateAfterAssetChange } from "../utils/assetInvalidation";
import { showSuccessToast } from "../utils/toast";

/** A chosen row of the owners to decide: `key` is the row's own (asset and pair), `pair` the two owners as the row showed them. */
export type ChosenQuestion = { key: string; assetId: number; pair: OwnerQuestionPair };

/** Which rows, by their keys. */
type Settled = (key: string) => boolean;

/** Where a run ended early: what was answered, after how many answers, and of how many rows. */
export type AnswerStop = { error: unknown; done: number; count: number };

/** What a run did and did not: the rows it is done with, how many of them had changed or are gone, and what ended it early. */
export type AnswerReport = { settled: Settled; skipped: number; stopped: AnswerStop | null };

type Run = { answer: OwnerAnswer; rows: ReadonlyArray<ChosenQuestion> };

/** Every run is under this key: so that a page that was left and opened again knows that one is going, and how one ended. */
const RUN_KEY = ["ownerQuestions", "bulkRun"];

/** An answer refused like this is not wanted any more: the owners are others than were shown, or the asset is gone. */
const noLongerSo = (error: unknown) =>
  error instanceof ApiError && (error.status === 404 || (error.status === 409 && error.type === OWNER_QUESTION_CHANGED));

/**
 * One request for each row, in the order of the list, each standing by itself. A row that has changed or whose asset is gone is
 * counted and passed over; any other refusal or failure ends the run.
 */
async function answerRows({ answer, rows }: Run, ours: () => boolean): Promise<AnswerReport & { answered: number }> {
  const handled = new Set<string>();
  let skipped = 0;
  let stopped: AnswerStop | null = null;
  for (const { key, assetId, pair } of rows) {
    if (!ours()) break;
    try {
      await answerOwnerQuestion(assetId, answer, pair);
    } catch (error) {
      if (!noLongerSo(error)) {
        stopped = { error, done: handled.size - skipped, count: rows.length };
        break;
      }
      skipped += 1;
    }
    handled.add(key);
  }
  return { answered: handled.size - skipped, skipped, settled: (key) => handled.has(key), stopped };
}

/** The runs that have ended are forgotten: what they had to say has been on screen. */
function forgetEnded(queryClient: QueryClient) {
  const cache = queryClient.getMutationCache();
  for (const run of cache.findAll({ mutationKey: RUN_KEY, status: "success" })) cache.remove(run);
}

/**
 * Answering several questions of owners at once. One run at a time and one request after another; what is shown is read again once,
 * at the end. A run is a mutation: it goes on when the page is left, a page opened again waits for it, and what it has to say is
 * kept until it is dismissed or the next run starts (`reports`). It does not go on when the person has signed out: the rest would be
 * sent in the name of whoever signed in next.
 */
export function useOwnerQuestionsBulk() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const running = useIsMutating({ mutationKey: RUN_KEY }) > 0;

  const run = useMutation({
    mutationKey: RUN_KEY,
    // Kept until a page has said how it ended.
    gcTime: Infinity,
    // Without a network it fails as any request does, rather than wait for one.
    networkMode: "always",
    mutationFn: async (asked: Run): Promise<AnswerReport> => {
      const owner = sessionBoundary();
      const ours = () => ownsCurrentSession(owner);
      const { answered, ...report } = await answerRows(asked, ours);
      if (!ours()) return { settled: report.settled, skipped: 0, stopped: null };
      // The list, the assets and their history (`OWNER_QUESTIONS_KEY` is under `assets`), the graph and the totals.
      await invalidateAfterAssetChange(queryClient);
      if (answered > 0) showSuccessToast(t("owners.questions.bulk.answered", { count: answered }));
      return report;
    },
  });
  const ended = useMutationState({
    filters: { mutationKey: RUN_KEY, status: "success" },
    select: (mutation) => mutation,
  });

  return {
    running,
    /** [done] is told of the run only while this page is there. */
    answer: (answer: OwnerAnswer, rows: ReadonlyArray<ChosenQuestion>, done: (report: AnswerReport) => void) => {
      // Asked of the cache and not of a render: a second press comes before one does.
      if (rows.length === 0 || queryClient.isMutating({ mutationKey: RUN_KEY }) > 0) return;
      forgetEnded(queryClient);
      run.mutate({ answer, rows }, { onSuccess: done });
    },
    /** How the last runs ended, where there is something to say. */
    reports: ended.flatMap((mutation) => {
      const report = mutation.state.data as AnswerReport | undefined;
      if (!report || (report.stopped === null && report.skipped === 0)) return [];
      return [{ id: mutation.mutationId, report, dismiss: () => queryClient.getMutationCache().remove(mutation) }];
    }),
  };
}
