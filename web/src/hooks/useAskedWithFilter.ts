import { useState } from "react";

/**
 * Whether the answer a list shows was asked with a filter, for choosing between "none yet" and "nothing matches".
 *
 * The filter box, the debounced value and the answer move one after the other: a box that has just been cleared still shows the
 * rows (or the empty list) of the filter it held, and a filter just typed has no answer yet. So the text cannot be chosen from the
 * box. `applied` is what the current request is asked with (the debounced values the query key holds); while the data on screen is
 * the previous answer kept as placeholder data, the previous `applied` stays in force.
 */
export function useAskedWithFilter(applied: boolean, isPlaceholderData: boolean): boolean {
  const [shown, setShown] = useState(applied);
  // Derived state, set while rendering: the answer on screen is the current one, so it was asked with the current filters.
  if (!isPlaceholderData && shown !== applied) setShown(applied);
  return shown;
}
