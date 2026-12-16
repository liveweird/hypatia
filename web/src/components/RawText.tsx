import { useId, useState } from "react";
import { Anchor, Text, type TextProps } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { CLAMP_CHARS, CLAMP_LINES, clampText } from "../utils/visibleText";
import MarkedText from "./MarkedText";

// What the toggle adds is not part of the text: it must not be copied with it.
const NOT_COPIED = { userSelect: "none" } as const;

/**
 * Text exactly as it is, for a person who has to decide on it: no Markdown (a link definition renders to nothing), line breaks
 * kept, and every character that draws nothing shown as a mark with its code point. A long text is cut and says how much more
 * there is; one button, which keeps its place and the focus, opens it in place and closes it again. A caller that needs to know
 * (or to open it for the reader) controls it with `open` and `onOpenChange`.
 */
export default function RawText({
  text,
  open: controlledOpen,
  onOpenChange,
  ...props
}: { text: string; open?: boolean; onOpenChange?: (open: boolean) => void } & Omit<TextProps, "children">) {
  const { t, i18n } = useTranslation();
  const [ownOpen, setOwnOpen] = useState(false);
  const open = controlledOpen ?? ownOpen;
  const setOpen = (next: boolean) => {
    setOwnOpen(next);
    onOpenChange?.(next);
  };
  const id = useId();
  const { shown, hidden } = clampText(text, CLAMP_CHARS, CLAMP_LINES);
  return (
    <Text
      size="sm"
      component="div"
      style={{ whiteSpace: "pre-wrap", overflowWrap: "anywhere", unicodeBidi: "isolate" }}
      {...props}
    >
      <span id={id}>
        <MarkedText text={open ? text : shown} />
      </span>
      {hidden > 0 && (
        <>
          <span style={NOT_COPIED}>{open ? " " : "… "}</span>
          <Anchor
            component="button"
            type="button"
            size="xs"
            fw={600}
            style={NOT_COPIED}
            aria-expanded={open}
            aria-controls={id}
            onClick={() => setOpen(!open)}
          >
            {open ? t("suggestions.text.showLess") : t("suggestions.text.showAll", { count: hidden, formatted: hidden.toLocaleString(i18n.language) })}
          </Anchor>
        </>
      )}
    </Text>
  );
}
