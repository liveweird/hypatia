import { useState } from "react";

/**
 * Counts the times a modal that stays mounted was opened. As the `key` of its form it starts the form anew each time. Mantine takes
 * the content away only once the modal has faded out: opened again before that, for another thing perhaps, a form without the key
 * still holds what was typed for the one before, and saving would write it there.
 */
export function useOpening(opened: boolean): number {
  const [seen, setSeen] = useState({ opened, count: 0 });
  if (seen.opened === opened) return seen.count;
  // While rendering, so that the form of before is never drawn for the new thing.
  const count = seen.count + (opened ? 1 : 0);
  setSeen({ opened, count });
  return count;
}
