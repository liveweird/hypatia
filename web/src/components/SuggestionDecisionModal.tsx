import type { Suggestion } from "../api/suggestions";
import type { useSuggestionDecisions } from "../hooks/useSuggestionDecisions";
import SuggestionApproveModal from "./SuggestionApproveModal";
import SuggestionRejectModal from "./SuggestionRejectModal";

/** The dialogs of deciding: rejecting rows with a reason, or approving one row anyway or with another value. */
export type DecisionModal =
  | { kind: "reject"; rows: ReadonlyArray<Suggestion> }
  | { kind: "approve"; row: Suggestion; mode: "force" | "edit" };

/**
 * The open dialog of a decision, wired to `useSuggestionDecisions`: a rejection goes through it (so it is one at a time, and its
 * report and failure are the page's), an approval makes its own request and refreshes what it touched. `onClose(true)` says that
 * the decision was made, so the one who opened the dialog can tell what the focus has lost.
 */
export default function SuggestionDecisionModal({
  modal,
  decisions,
  onClose,
}: {
  modal: DecisionModal;
  decisions: Pick<ReturnType<typeof useSuggestionDecisions>, "busy" | "error" | "clearError" | "decide">;
  onClose: (decided: boolean) => void;
}) {
  if (modal.kind === "approve") {
    return <SuggestionApproveModal suggestion={modal.row} mode={modal.mode} onClose={() => onClose(false)} />;
  }
  return (
    <SuggestionRejectModal
      rows={modal.rows}
      busy={decisions.busy}
      error={decisions.error}
      onEdited={decisions.clearError}
      onClose={() => onClose(false)}
      onSubmit={async (reason) => {
        if (await decisions.decide("reject", modal.rows, reason)) onClose(true);
      }}
    />
  );
}
