import { useId } from "react";
import { Switch, Tooltip } from "@mantine/core";
import { useTranslation } from "react-i18next";

/**
 * Whether the graph leaves out what has no link. A focus is made of links and the server ignores the parameter there, so the switch
 * then keeps what was chosen, does nothing, and says why (in a tooltip and as its description) without losing the focus.
 */
export default function GraphOnlyLinked({ value, focused, onChange }: { value: boolean; focused: boolean; onChange: (value: boolean) => void }) {
  const { t } = useTranslation();
  const hintId = useId();
  return (
    <Tooltip label={t("graph.onlyLinkedFocused")} disabled={!focused} multiline maw={300} events={{ hover: true, focus: true, touch: true }}>
      <div>
        <Switch
          size="sm"
          label={t("graph.onlyLinked")}
          checked={value}
          onChange={(event) => {
            if (!focused) onChange(event.currentTarget.checked);
          }}
          aria-disabled={focused || undefined}
          aria-describedby={focused ? hintId : undefined}
          styles={focused ? { track: { opacity: 0.5, cursor: "default" }, label: { cursor: "default" } } : undefined}
        />
        <span id={hintId} hidden>
          {t("graph.onlyLinkedFocused")}
        </span>
      </div>
    </Tooltip>
  );
}
