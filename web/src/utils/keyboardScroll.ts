import type { ScrollAreaProps } from "@mantine/core";

/**
 * For the `scrollAreaProps` of a table that may hold nothing that takes the focus: the scrolling area takes it itself, so that the
 * keyboard can move a table that is wider than the screen. A table with a link or a button in every row does not need it.
 */
export const keyboardScroll = (label: string): Partial<ScrollAreaProps> => ({
  viewportProps: { tabIndex: 0, role: "region", "aria-label": label },
});
