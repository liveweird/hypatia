// The second request of the owner's form, which ties it to a team of Toadie or takes the tie off, and the words for its refusals.

import type { TFunction } from "i18next";
import { ApiError } from "../api/http";
import { TOADIE_NOT_READY, TOADIE_TEAM_TAKEN, tieOwnerToTeam, untieOwnerFromTeam, type Owner } from "../api/owners";
import { TOADIE_NOT_ENABLED } from "../api/toadie";
import type { PickedOption } from "../components/SearchPicker";
import { isDatabaseBusy, saveErrorMessage } from "./saveError";

/** What the form asks for the team: nothing (`undefined`), no tie (`null`), or the team of the picked identifier. */
export type TeamChoice = PickedOption | null | undefined;

export type TeamFailure = { step: "tie" | "untie"; error: unknown };

/** Sends what was chosen for the team of the saved owner `id`, if anything; null where nothing failed. */
export async function applyTeamChoice(id: number, choice: TeamChoice, tied: boolean): Promise<TeamFailure | null> {
  if (choice === undefined || (choice === null && !tied)) return null;
  const step = choice === null ? "untie" : "tie";
  try {
    if (choice === null) await untieOwnerFromTeam(id);
    else await tieOwnerToTeam(id, choice.value);
  } catch (error) {
    // There is no tie to take off: what was asked for is so.
    if (step === "untie" && error instanceof ApiError && error.status === 404) return null;
    return { step, error };
  }
  return null;
}

/** Why a team that another owner has was refused: that owner by name where `instance` leads to one of the list. */
function takenMessage(instance: string | undefined, owners: readonly Owner[], t: TFunction): string {
  const other = owners.find((owner) => instance === `/api/v1/owners/${owner.id}`);
  return other ? t("owners.error.teamTakenBy", { name: other.name }) : t("owners.error.teamTaken");
}

export function teamErrorMessage({ error }: TeamFailure, owners: readonly Owner[], t: TFunction): string {
  // The wait these two give up on is for the reading of Toadie, not for a database: the answer names none.
  if (isDatabaseBusy(error)) return t("owners.error.teamBusy");
  if (error instanceof ApiError) {
    if (error.type === TOADIE_NOT_ENABLED) return t("owners.error.toadieOff");
    // The owner that has the team is not always found, and then `instance` is absent.
    if (error.type === TOADIE_TEAM_TAKEN) return takenMessage(error.instance, owners, t);
    if (error.type === TOADIE_NOT_READY) return t("owners.error.teamNotReady");
  }
  return saveErrorMessage(error, t, {
    forbidden: "owners.error.permission",
    notFound: "owners.error.gone",
    invalid: "owners.error.teamUnknown",
    failedStatus: "common.error.actionFailedStatus",
    failed: "common.error.actionFailed",
  });
}
