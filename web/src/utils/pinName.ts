import type { Pin } from "./filterFields";

/** What a pin is called: the name the API gave it, or its number while it has none. The number is no name, so it can mislead nobody. */
export const pinName = (pin: Pin): string => (pin.label === "" ? `#${pin.id}` : pin.label);
