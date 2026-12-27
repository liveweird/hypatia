import { useEffect, useLayoutEffect, useRef, type RefObject } from "react";

/** The focus is nowhere: what had it has left the page. */
export const focusIsLost = () => document.activeElement === document.body || !document.activeElement?.isConnected;

/**
 * A button that takes itself off the page (by clearing what it was there for) would leave the keyboard on the body. `keep` is
 * called as it is pressed; once it has gone, the focus goes to [anchor]. Not while [dialogOpen]: what goes then goes from behind a
 * dialog, which has the keyboard, and whoever closes it says where that goes.
 */
export function useFocusAfterRemoval(anchor: RefObject<HTMLElement | null>, dialogOpen = false) {
  const pressed = useRef<Element | null>(null);
  useLayoutEffect(() => {
    if (!pressed.current || pressed.current.isConnected) return;
    pressed.current = null;
    if (!dialogOpen && focusIsLost()) anchor.current?.focus();
  });
  return () => {
    if (!focusIsLost()) pressed.current = document.activeElement;
  };
}

/**
 * A button that waits for an answer is disabled, and the browser may take the keyboard from it: after a failure it gets [target],
 * unless the person has put it somewhere else meanwhile.
 */
export function useFocusAfterFailure(failed: boolean, target: () => HTMLElement | null | undefined) {
  useEffect(() => {
    if (failed && focusIsLost()) target()?.focus();
    // What [target] finds is asked for as the failure arrives, and not again.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [failed]);
}
