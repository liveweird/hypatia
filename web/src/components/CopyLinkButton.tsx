import { useEffect, useRef, useState } from "react";
import { Button, Text, TextInput } from "@mantine/core";
import { IconLink } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { ViewLink } from "../hooks/useViewFilters";

/**
 * "Copy link" beside the Filters button: the address of the view as it is applied (never a half-typed text), absolute, of this
 * origin. The result is said in a polite live region, as a new message at every press, so a screen reader hears it each time; it belongs to the address it was for. A browser that refuses (or has no clipboard:
 * plain http on a host that is not localhost) gets the address in a field, selected, to copy by hand. It only copies: nothing is
 * decided, saved or sent.
 */
export default function CopyLinkButton({ link }: { link: ViewLink }) {
  const { t } = useTranslation();
  // The outcome belongs to the address it was for: once the view has another address it is gone, and coming back to the first does
  // not bring it back. `n` makes every press a new message.
  const [outcome, setOutcome] = useState<{ href: string; how: "copied" | "manual"; n: number } | null>(null);
  if (outcome !== null && outcome.href !== link.href) setOutcome(null);
  const how = outcome?.how ?? null;
  const field = useRef<HTMLInputElement>(null);
  useEffect(() => {
    if (how === "manual") {
      field.current?.focus();
      field.current?.select();
    }
  }, [how, outcome?.n]);

  async function copy() {
    const href = link.href;
    try {
      await navigator.clipboard.writeText(href);
      setOutcome((before) => ({ href, how: "copied", n: (before?.n ?? 0) + 1 }));
    } catch {
      // No clipboard, or it was refused.
      setOutcome((before) => ({ href, how: "manual", n: (before?.n ?? 0) + 1 }));
    }
  }

  return (
    <>
      <Button variant="default" size="xs" leftSection={<IconLink size={16} />} onClick={() => void copy()}>
        {t("common.link.copy")}
      </Button>
      <Text component="span" size="xs" c="dimmed" aria-live="polite">
        {/* A live region announces what is added to it: a message that is a new node is read at every press. */}
        {how === "copied" && <span key={outcome?.n}>{t("common.link.copied")}</span>}
      </Text>
      {how === "manual" && (
        <TextInput
          ref={field}
          size="xs"
          readOnly
          label={t("common.link.manualLabel")}
          description={t("common.link.manualHint")}
          value={link.href}
          onFocus={(event) => event.currentTarget.select()}
          w={360}
        />
      )}
    </>
  );
}
