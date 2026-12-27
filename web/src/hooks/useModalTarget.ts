import { useCallback, useState } from "react";

/**
 * The open state of a form modal that edits one thing. The modal stays mounted and only `opened` toggles, so Mantine can
 * return the focus to the control that opened it (a modal that is unmounted with its flag cannot); `target` keeps the
 * last value after closing, so the title and the form do not change while the modal fades out. `opening` counts the times it was
 * opened: part of a form's `key`, it starts the form anew also where the modal is opened again before it has faded out.
 */
export function useModalTarget<T>(initial: T | null = null) {
  const [state, setState] = useState<{ opened: boolean; target: T | null; opening: number }>({
    opened: initial !== null,
    target: initial,
    opening: 0,
  });
  // The same function at every render, so that a subscription may close the modal.
  const close = useCallback(() => setState((current) => ({ ...current, opened: false })), []);
  return {
    opened: state.opened,
    target: state.target,
    opening: state.opening,
    open: (target: T) => setState((current) => ({ opened: true, target, opening: current.opening + 1 })),
    close,
  };
}
