// What can colour the Lineage picture, as the words of its address. This module imports nothing, on purpose: `filterFields.ts`
// reads it and every list page loads that one, while the colouring itself (`lineageColours.ts`) brings the layout library along.

export const COLOURINGS = ["none", "transformation", "owner", "classification"] as const;
export type ColourBy = (typeof COLOURINGS)[number];
