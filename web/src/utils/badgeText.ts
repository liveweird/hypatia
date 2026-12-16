import type { MantineColor } from "@mantine/core";

/**
 * The text colour of a light-variant badge that reads at 4.5:1 or better on its own tint. The theme's own draws the text at shade 6
 * (2.5 to 4:1 for orange, teal and red), too pale for small text; these are darker in the light scheme and lighter in the dark one.
 * A colour that is not here passes as it is. Used where a badge is the only way a state is told (the suggestions list, the nav count).
 */
export const BADGE_TEXT: Partial<Record<MantineColor, string>> = {
  orange: "light-dark(#a33500, var(--mantine-color-orange-3))",
  teal: "light-dark(#066649, var(--mantine-color-teal-3))",
  red: "light-dark(#a61e1e, var(--mantine-color-red-3))",
};
