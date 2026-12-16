import { useContext } from "react";
import { UNSAFE_DataRouterContext, useBlocker, type BlockerFunction } from "react-router-dom";
import { useTranslation } from "react-i18next";
import { useBeforeUnloadGuard } from "../hooks/useBeforeUnloadGuard";
import ConfirmActionModal from "./ConfirmActionModal";

/**
 * Asks before typed values are lost: the browser does for a reload or a closed tab, a dialog does for everything that leaves
 * the page inside the app (a link, the menu, the command palette, the back button). Navigations that REPLACE pass: those are
 * the app's own, after a save or when the session ends. Ported from Lettuce. Render it while the form is open.
 */
export default function DiscardGuard({ dirty }: { dirty: boolean }) {
  useBeforeUnloadGuard(dirty);
  // Only a data router can hold a navigation; the page tests render under a plain MemoryRouter.
  const inDataRouter = useContext(UNSAFE_DataRouterContext) != null;
  return inDataRouter ? <NavigationGuard dirty={dirty} /> : null;
}

function NavigationGuard({ dirty }: { dirty: boolean }) {
  const { t } = useTranslation();
  const leaves: BlockerFunction = ({ currentLocation, nextLocation, historyAction }) =>
    dirty && historyAction !== "REPLACE" && nextLocation.pathname !== currentLocation.pathname;
  const blocker = useBlocker(leaves);
  return (
    <ConfirmActionModal
      opened={blocker.state === "blocked"}
      onClose={() => blocker.reset?.()}
      title={t("common.discard.title")}
      message={t("common.discard.message")}
      cancelLabel={t("common.action.keepEditing")}
      confirmLabel={t("common.action.discard")}
      onConfirm={() => blocker.proceed?.()}
    />
  );
}
