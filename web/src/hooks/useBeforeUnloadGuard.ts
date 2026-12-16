import { useEffect, useRef } from "react";

/**
 * The browser's own "leave this page?" prompt (`beforeunload`) while a form holds unsaved edits: it covers a reload, a
 * closed tab and a typed address. Ported from Lettuce and Flow (`useBeforeUnloadGuard`); the latest value is kept in a ref
 * so the listener is added once and never goes stale.
 *
 * It does NOT cover in-app navigation (a sidebar link, the back button). Lettuce holds those with the data router's
 * `useBlocker`, which needs `createBrowserRouter`; Hypatia runs on a plain `BrowserRouter` (`main.tsx`), where there is
 * no blocking API. Moving to a data router would let a confirm modal sit on top of this.
 */
export function useBeforeUnloadGuard(dirty: boolean) {
  const dirtyRef = useRef(dirty);
  useEffect(() => {
    dirtyRef.current = dirty;
  });

  useEffect(() => {
    const warn = (event: BeforeUnloadEvent) => {
      if (dirtyRef.current) event.preventDefault();
    };
    window.addEventListener("beforeunload", warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, []);
}
