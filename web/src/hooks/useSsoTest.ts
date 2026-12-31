import { useCallback, useEffect, useState } from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useLocation, useNavigate } from "react-router-dom";
import { LOGIN_OPTIONS_KEY, httpUrlOrNull } from "../api/auth";
import { SSO_SETTINGS_KEY, startSsoTest, type SsoTestProblem } from "../api/sso";
import { forgetSsoTest, hasStartedSsoTest, isUnsureSsoTest, rememberSsoTest, ssoTestCodeFromHash } from "../utils/ssoTest";

/** How long after a return that proves nothing the settings are read once more: a first callback may still be finishing. */
const READ_AGAIN_MILLIS = 10_000;

/**
 * The test sign-in as the Settings page knows it: the code it came back with, and the start of the next one. The code is read once
 * from `#sso_test=` and removed from the address, and the settings are read again whatever it says: what passed is what they say,
 * never what the address says, for anybody can link to it.
 */
export function useSsoTest() {
  const queryClient = useQueryClient();
  const location = useLocation();
  const navigate = useNavigate();
  // Both as they were on arrival: the memory is forgotten as soon as the code is read.
  const [arrived] = useState(() => ({ code: ssoTestCodeFromHash(location.hash), started: hasStartedSsoTest() }));
  const [returned, setReturned] = useState(arrived.code);

  const readAgain = useCallback(() => {
    void queryClient.invalidateQueries({ queryKey: SSO_SETTINGS_KEY });
    void queryClient.invalidateQueries({ queryKey: LOGIN_OPTIONS_KEY });
  }, [queryClient]);

  useEffect(() => {
    if (ssoTestCodeFromHash(location.hash) === null) return;
    forgetSsoTest();
    navigate({ pathname: location.pathname, search: location.search }, { replace: true, state: location.state });
    readAgain();
  }, [location.hash, location.pathname, location.search, location.state, navigate, readAgain]);

  useEffect(() => {
    if (arrived.code === null || !isUnsureSsoTest(arrived.code)) return;
    const timer = setTimeout(readAgain, READ_AGAIN_MILLIS);
    return () => clearTimeout(timer);
  }, [arrived, readAgain]);

  const start = useMutation({
    // The revision of the values on screen: a freshly read one would test another person's values unseen.
    mutationFn: (revision: number) => startSsoTest(revision),
    gcTime: 0,
    onMutate: () => setReturned(null),
    onSuccess: ({ authorizationUrl }) => {
      const url = httpUrlOrNull(authorizationUrl);
      if (url === null) {
        // What kept it from starting may be in the settings by now.
        void queryClient.invalidateQueries({ queryKey: SSO_SETTINGS_KEY });
        return;
      }
      rememberSsoTest();
      window.location.assign(url);
    },
    // A refusal for a newer revision: the card shows the latest, to be looked at before the next test.
    onError: () => queryClient.invalidateQueries({ queryKey: SSO_SETTINGS_KEY }),
  });

  let problem: SsoTestProblem | null = null;
  if (start.data && httpUrlOrNull(start.data.authorizationUrl) === null) problem = start.data.problem ?? "INTERNAL_FAILURE";

  const { reset } = start;
  /** What the last test said is of the settings as they were then. */
  const clear = useCallback(() => {
    setReturned(null);
    reset();
  }, [reset]);

  return {
    returned,
    /** Whether the return is of a test that this person is known to have started here. */
    started: arrived.started,
    problem,
    error: start.error,
    starting: start.isPending,
    start: (revision: number) => {
      if (!start.isPending) start.mutate(revision);
    },
    clear,
  };
}

export type SsoTestRound = ReturnType<typeof useSsoTest>;
