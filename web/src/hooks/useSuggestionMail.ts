import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { LOGIN_OPTIONS_KEY, loginOptions } from "../api/auth";
import { getUserId } from "../api/session";
import { getUser, setUserSuggestionMail, type UserResponse } from "../api/users";

export interface SuggestionMail {
  /** The signed-in person; null when nobody is signed in, and then there is no switch. */
  available: boolean;
  /** What the switch shows: the server's word, or what was just asked while that is being saved. */
  checked: boolean;
  /** The choice is not known (yet): nothing to switch. */
  unknown: boolean;
  /** A save is under way: another change waits for it. */
  saving: boolean;
  /** Why the choice could not be read, when it could not. */
  loadError: unknown;
  /** The deployment sends no mail at all: the switch is not offered as if it worked. Unknown counts as able. */
  cannotSend: boolean;
  /** The failure of the last save, until the next one; the switch then shows what the server holds. */
  error: unknown;
  set: (enabled: boolean) => void;
}

/**
 * The person's own choice to be written to about waiting suggestions (`PUT /users/{id}/suggestion-mail`, theirs alone). It is read
 * from `GET /users/{id}` (the `["user", id]` key of the user menu) and saved at once, with no guess ahead of the server: while it is
 * saved the switch shows what was asked, and after a failure the server is asked again, so the switch shows what it holds. Whether
 * the deployment can send mail at all comes from `GET /login/options` (`mailEnabled`), the one public answer about it.
 */
export function useSuggestionMail(): SuggestionMail {
  const userId = getUserId();
  const queryClient = useQueryClient();
  const key = ["user", userId];
  const user = useQuery({ queryKey: key, queryFn: () => getUser(userId!), enabled: userId !== null });
  const options = useQuery({ queryKey: LOGIN_OPTIONS_KEY, queryFn: loginOptions, retry: false, staleTime: 5 * 60_000 });
  const save = useMutation({
    mutationFn: (enabled: boolean) => setUserSuggestionMail(userId!, enabled),
    onSuccess: (_, enabled) => queryClient.setQueryData<UserResponse>(key, (old) => old && { ...old, suggestionMail: enabled }),
    onError: () => queryClient.invalidateQueries({ queryKey: key }),
  });
  return {
    available: userId !== null,
    checked: save.isPending ? (save.variables ?? false) : (user.data?.suggestionMail ?? false),
    unknown: user.data === undefined,
    saving: save.isPending,
    loadError: user.error,
    cannotSend: options.data?.mailEnabled === false,
    error: save.error,
    set: (enabled) => save.mutate(enabled),
  };
}
