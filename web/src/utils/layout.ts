/**
 * The page-width vocabulary. Every page starts full-bleed on the canvas under a
 * `PageHeader`; prose that reads badly stretched — such as the changelog —
 * caps itself with CONTENT_MAX_WIDTH, and the simple field forms with FORM_MAX_WIDTH. Both
 * are LEFT-aligned caps, never centred Containers: the header above stays anchored to the
 * page's left edge on every screen, so the eye never hunts for it.
 */
export const CONTENT_MAX_WIDTH = 1120;
export const FORM_MAX_WIDTH = 640;

/** For a button whose words name assets: they wrap in a narrow panel, and are never cut. */
export const WRAPPING_BUTTON = {
  root: { height: "auto", maxWidth: "100%" },
  label: { whiteSpace: "normal", textAlign: "left", overflowWrap: "anywhere" },
} as const;
