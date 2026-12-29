import { useCallback, useState } from "react";

/**
 * The open state of a form modal that edits one thing. The modal stays mounted and only `opened` toggles, so Mantine can
 * return the focus to the control that opened it (a modal that is unmounted with its flag cannot); `target` keeps the
 * last value after closing, so the title and the form do not change while the modal fades out. What starts
 * the form anew is the modal's own (`useOpening`).
 */
export function useModalTarget<T>(initial: T | null = null) {
  const [state, setState] = useState<{ opened: boolean; target: T | null }>({
    opened: initial !== null,
    target: initial,
  });
  // The same function at every render, so that a subscription may close the modal.
  const close = useCallback(() => setState((current) => ({ ...current, opened: false })), []);
  return {
    opened: state.opened,
    target: state.target,
    open: (target: T) => setState({ opened: true, target }),
    close,
  };
}
