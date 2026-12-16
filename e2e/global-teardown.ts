import { existsSync, rmSync } from "node:fs";
import { STARTED_MARKER } from "./global-setup";
import { compose, PROJECT } from "./stack";

export default async function globalTeardown(): Promise<void> {
  // Only tear down what the suite started (a reused stack keeps running). The project is the suite's own,
  // so its database volume goes with it; a project named like the development stack keeps its volume.
  if (!existsSync(STARTED_MARKER)) return;
  const dropVolume = PROJECT !== "hypatia";
  console.log(`[e2e] Stopping the stack: docker compose -p ${PROJECT} down${dropVolume ? " -v" : ""} …`);
  compose(["down", ...(dropVolume ? ["-v"] : [])], { inherit: true });
  rmSync(STARTED_MARKER, { force: true });
}
