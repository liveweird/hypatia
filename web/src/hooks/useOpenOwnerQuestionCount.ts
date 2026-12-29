import { useQuery } from "@tanstack/react-query";
import { countOpenOwnerQuestions } from "../api/ownerQuestions";
import { OWNER_QUESTIONS_KEY } from "./useOwnerAnswer";
import { useToadieRead } from "./useToadieReading";

const REFRESH_MS = 60_000;

/**
 * How many owners wait for a decision, for the badge in the navigation and the banner of the overview. Asked only where Toadie is read:
 * elsewhere nothing is sent and the count is zero. Refetched every minute while the tab is visible and, its key being under
 * `OWNER_QUESTIONS_KEY`, whenever the assets are read again (an answer, an edit, a later reading of Toadie). It is a hint, never an
 * error: until it is known, and when it cannot be fetched, the count is zero and nothing is shown.
 */
export function useOpenOwnerQuestionCount(): number {
  const read = useToadieRead() === true;
  const { data } = useQuery({
    // A word where the list's key has its filters, so the two are never one entry.
    queryKey: [...OWNER_QUESTIONS_KEY, "openCount"],
    queryFn: countOpenOwnerQuestions,
    enabled: read,
    refetchInterval: REFRESH_MS,
    staleTime: REFRESH_MS / 2,
  });
  // What was counted before reading was switched off stays in the cache and is not shown.
  return read ? (data ?? 0) : 0;
}
