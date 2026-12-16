import { useMemo, type ReactNode } from "react";
import { Drawer, MantineThemeProvider, Modal, createTheme } from "@mantine/core";
import { useTranslation } from "react-i18next";

/**
 * The defaults of Mantine components that carry a TRANSLATED text, set once for the whole app: the close button of every
 * modal and drawer (an icon with no name of its own) is called "Close" / "Zamknij". The theme itself is static, so these
 * ride a nested theme provider that merges over it and is rebuilt when the language changes. Mount it inside the
 * `MantineProvider`, around everything that can open a modal or a drawer; no modal sets `closeButtonProps` itself.
 */
export default function LocalizedDefaults({ children }: { children: ReactNode }) {
  const { t } = useTranslation();
  const close = t("common.action.close");
  const localized = useMemo(() => {
    const closeButtonProps = { "aria-label": close };
    return createTheme({
      components: {
        Modal: Modal.extend({ defaultProps: { closeButtonProps } }),
        Drawer: Drawer.extend({ defaultProps: { closeButtonProps } }),
      },
    });
  }, [close]);
  return <MantineThemeProvider theme={localized}>{children}</MantineThemeProvider>;
}
