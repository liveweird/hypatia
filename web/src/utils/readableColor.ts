/** The colours of the palette besides the grays. Their text is darkened in the light scheme, all by the same rule. */
const CHROMATIC = new Set(["red", "pink", "grape", "violet", "indigo", "blue", "cyan", "teal", "green", "lime", "yellow", "orange"]);

/** A chromatic colour of the palette, dark enough to be read or seen on a light surface. */
export const darkened = (color: string) => `color-mix(in srgb, var(--mantine-color-${color}-9), black 30%)`;

/**
 * The text colour of a light or an outlined surface (a badge, the title of an alert) that reads at 4.5:1 or better, on a hovered row
 * too. Mantine's own does not: in the light scheme it gives 2.7 for yellow, 3.6 for orange and 4.3 for teal on their own tint, and as
 * an outline 3.8 for red; in the dark one an outline gives 3.3 for violet and 1.5 for "dark". There every outline takes the text of
 * the light variant, which is far above. Undefined where Mantine's own is right (the brand, a filled surface, gray).
 * The theme applies it, so no page sets a text colour of its own; `e2e/tests/accessibility.spec.ts` measures it.
 */
export function readableColor(color: string | undefined, variant: string | undefined): string | undefined {
  if (color === undefined || (variant !== "light" && variant !== "outline")) return undefined;
  const inTheDark = `var(--mantine-color-${color}-light-color)`;
  if (CHROMATIC.has(color)) return `light-dark(${darkened(color)}, ${inTheDark})`;
  if (color === "dark" && variant === "outline") return `light-dark(var(--mantine-color-dark-outline), ${inTheDark})`;
  return undefined;
}
