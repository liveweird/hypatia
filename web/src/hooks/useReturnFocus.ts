import { useRef } from "react";

/**
 * The focus of a dialog that is mounted only while it is open: Mantine cannot hand it back when the dialog closes, so the page does.
 * `remember` notes what has the focus as the dialog opens; `restore` gives it back once the dialog has left the page, or, when what
 * had it is gone (a row that was decided), to what `fallback` finds then.
 */
export function useReturnFocus() {
  const opener = useRef<HTMLElement | null>(null);
  return {
    remember: () => {
      opener.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    },
    restore: (fallback: () => HTMLElement | null) => {
      const back = opener.current;
      opener.current = null;
      requestAnimationFrame(() => (back?.isConnected ? back : fallback())?.focus());
    },
  };
}
