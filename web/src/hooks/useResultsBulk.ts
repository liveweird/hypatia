import { useRef, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { bulkUpdateAssetMetadata } from "../api/assets";
import { ApiError } from "../api/http";
import { createLineageExemption } from "../api/lineageChecks";
import { invalidateAfterAssetChange } from "../utils/assetInvalidation";
import { showSuccessToast } from "../utils/toast";
import { useModalTarget } from "./useModalTarget";

/**
 * A ticked row of the results to check, as far as a request and a message need it, so that rows of other pages are not kept.
 * `key` is the row's own (`fromId:toId:classificationId`), `at` its place in the list when it was ticked.
 */
export type PickedResult = { key: string; fromId: number; toId: number; classificationId: number; name: string; at: number };

/** Which rows, by their keys. */
type Settled = (key: string) => boolean;

const NONE: ReadonlyMap<string, PickedResult> = new Map();

/** A mark settles every row of its result for that classification, from whatever source. */
export function rowsOfMarked(marked: ReadonlyArray<{ toId: number; classificationId: number }>): Settled {
  const results = new Set(marked.map((row) => `${row.toId}:${row.classificationId}`));
  return (key) => results.has(key.slice(key.indexOf(":") + 1));
}

/**
 * The rows ticked on the list. They belong to the filters they were ticked under ([scope]): the rows of another filter are not on
 * screen, so they must not be settled unseen. A change of page keeps them.
 */
export function useResultsSelection(scope: string) {
  const [selection, setSelection] = useState<{ scope: string; rows: ReadonlyMap<string, PickedResult> }>({ scope, rows: NONE });
  const rows = selection.scope === scope ? selection.rows : NONE;
  return {
    rows,
    /** In the order of the list. */
    picked: [...rows.values()].sort((a, b) => a.at - b.at),
    tick: (ticked: ReadonlyArray<PickedResult>, on: boolean) => {
      const next = new Map(rows);
      for (const row of ticked) {
        if (on) next.set(row.key, row);
        else next.delete(row.key);
      }
      setSelection({ scope, rows: next });
    },
    /** What has been settled, by a run or by a row's own buttons, is not selected any more. */
    drop: (gone: Settled) =>
      setSelection((current) => ({ scope: current.scope, rows: new Map([...current.rows].filter(([key]) => !gone(key))) })),
    clear: () => setSelection({ scope, rows: NONE }),
  };
}

/** The rows of each classification: the bulk edit of assets would put every classification it is given on every asset. */
function byClassification(picked: ReadonlyArray<PickedResult>) {
  const groups = new Map<number, [PickedResult, ...PickedResult[]]>();
  for (const row of picked) {
    const group = groups.get(row.classificationId);
    if (group) group.push(row);
    else groups.set(row.classificationId, [row]);
  }
  return [...groups.values()];
}

/** A decision refused like this is not wanted any more: the row is marked, decided or gone, which leaves nothing to decide. */
const noLongerSo = (error: unknown) => error instanceof ApiError && (error.status === 404 || error.status === 409);

/**
 * Settling several rows at once, with the dialogs that ask first. One run at a time and one request after another; what is shown is
 * read again once, at the end of the run, as only a few reads of the list are answered at a time. A dialog's target is how many rows
 * it was opened for.
 */
export function useResultsBulk() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const marking = useModalTarget<number>();
  const deciding = useModalTarget<number>();
  const busy = useRef(false);
  const [running, setRunning] = useState(false);
  /** Why marking ended early, and the classification it was at. */
  const [markFailure, setMarkFailure] = useState<{ error: unknown; name: string } | null>(null);
  const [progress, setProgress] = useState<{ done: number; count: number } | null>(null);
  /** What ended the decisions early, and after how many rows. */
  const [stopped, setStopped] = useState<{ error: unknown; done: number; count: number } | null>(null);
  /** How many rows the decisions found with nothing left to decide, until the person has read it. */
  const [left, setLeft] = useState(0);

  async function inOneRun(picked: ReadonlyArray<PickedResult>, work: () => Promise<void>) {
    if (busy.current) return;
    // Nothing is selected while a dialog fades out after its run, or once the filters have changed under it.
    if (picked.length === 0) {
      marking.close();
      deciding.close();
      return;
    }
    busy.current = true;
    setRunning(true);
    try {
      await work();
    } finally {
      busy.current = false;
      setRunning(false);
    }
  }

  /**
   * Marks the result of every row with the row's classification: one request for each classification. A request that fails changed
   * nothing for sure or left no answer; the run ends there. [settle] is told which rows the answered requests have settled.
   */
  const mark = (picked: ReadonlyArray<PickedResult>, settle: (settled: Settled) => void) =>
    inOneRun(picked, async () => {
      setMarkFailure(null);
      let changed = 0;
      const marked: PickedResult[] = [];
      let failure: { error: unknown; name: string } | null = null;
      for (const group of byClassification(picked)) {
        try {
          const answer = await bulkUpdateAssetMetadata({
            assetIds: [...new Set(group.map((row) => row.toId))],
            addClassificationIds: [group[0].classificationId],
          });
          changed += answer.changed;
          marked.push(...group);
        } catch (error) {
          failure = { error, name: group[0].name };
          break;
        }
      }
      await invalidateAfterAssetChange(queryClient);
      // A result that was marked already is a success too.
      if (changed > 0 || failure === null) showSuccessToast(t("lineage.checks.bulk.marked", { count: changed }));
      settle(rowsOfMarked(marked));
      if (failure === null) marking.close();
      else setMarkFailure(failure);
    });

  /**
   * Says of every row that its result does not need the classification, with one reason: a request for each, in the order of the
   * list, each standing by itself. A row with nothing left to decide is counted and passed over; any other refusal or failure ends
   * the run. [settle] is told which rows are done or passed over.
   */
  const decide = (picked: ReadonlyArray<PickedResult>, note: string | null, settle: (settled: Settled) => void) =>
    inOneRun(picked, async () => {
      const count = picked.length;
      const handled = new Set<string>();
      let skipped = 0;
      let failure: { error: unknown } | null = null;
      setStopped(null);
      setProgress({ done: 0, count });
      for (const { key, fromId, toId, classificationId } of picked) {
        try {
          await createLineageExemption({ fromId, toId, classificationId, note });
        } catch (error) {
          if (!noLongerSo(error)) {
            failure = { error };
            break;
          }
          skipped += 1;
        }
        handled.add(key);
        setProgress({ done: handled.size, count });
      }
      await invalidateAfterAssetChange(queryClient);
      const decided = handled.size - skipped;
      if (decided > 0) showSuccessToast(t("lineage.checks.bulk.decided", { count: decided }));
      // Added to what an earlier try of this dialog passed over, which the dialog has kept from being read.
      setLeft((before) => before + skipped);
      settle((key) => handled.has(key));
      if (failure === null) deciding.close();
      else setStopped({ error: failure.error, done: handled.size, count });
    });

  return {
    running,
    marking,
    markFailure,
    openMark: (count: number) => {
      setMarkFailure(null);
      setLeft(0);
      marking.open(count);
    },
    mark,
    deciding,
    progress,
    stopped,
    openDecision: (count: number) => {
      setStopped(null);
      setLeft(0);
      deciding.open(count);
    },
    decide,
    left,
    dismissLeft: () => setLeft(0),
  };
}
