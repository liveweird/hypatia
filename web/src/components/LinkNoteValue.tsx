import { Text, type TextProps } from "@mantine/core";
import { useTranslation } from "react-i18next";
import RawText from "./RawText";
import type { TextDisclosure } from "./SuggestionChange";

/** The note of a link as a reviewer reads it (`RawText`), or, where there is none, that said in words. */
export default function LinkNoteValue({
  note,
  disclosure,
  ...props
}: { note: string | null; disclosure?: TextDisclosure } & Pick<TextProps, "size" | "c">) {
  const { t } = useTranslation();
  if (note === null) {
    return (
      <Text fs="italic" {...props}>
        {t("suggestions.correction.noNote")}
      </Text>
    );
  }
  return <RawText text={note} miw={0} {...props} {...disclosure} />;
}
