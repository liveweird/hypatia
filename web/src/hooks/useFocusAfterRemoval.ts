import { useLayoutEffect, useRef, type RefObject } from "react";

/** The focus is nowhere: what had it has left the page. */
export const focusIsLost = () => document.activeElement === document.body || !document.activeElement?.isConnected;

/**
 * A button that takes itself off the page (by clearing what it was there for) would leave the keyboard on the body. `keep` is
 * called as it is pressed; once it has gone, the focus goes to [anchor].
 */
export function useFocusAfterRemoval(anchor: RefObject<HTMLElement | null>) {
  const pressed = useRef<Element | null>(null);
  useLayoutEffect(() => {
    if (!pressed.current || pressed.current.isConnected) return;
    pressed.current = null;
    if (focusIsLost()) anchor.current?.focus();
  });
  return () => {
    if (!focusIsLost()) pressed.current = document.activeElement;
  };
}
