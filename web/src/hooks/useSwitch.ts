import { useQuery } from "@tanstack/react-query";
import { isAdmin } from "../api/session";
import { SWITCHES_KEY, listSwitches, type AppSwitchName } from "../api/switches";

/** One switch as the server holds it. Only an administrator is told, so only one asks. Every reader shares one read. */
export function useSwitch(name: AppSwitchName) {
  return useQuery({
    queryKey: SWITCHES_KEY,
    queryFn: listSwitches,
    enabled: isAdmin(),
    select: (list) => list.items.find((item) => item.name === name),
  });
}

/** True only while the server says that the switch is off: not while it is read, and not when it cannot be. */
export function useSwitchedOff(name: AppSwitchName): boolean {
  const { data, isError } = useSwitch(name);
  return !isError && data?.enabled === false;
}
