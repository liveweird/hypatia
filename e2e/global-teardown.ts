import { existsSync, rmSync } from "node:fs";
import { REDIS_MARKER, STARTED_MARKER } from "./global-setup";
import { compose, PROJECT } from "./stack";

export default async function globalTeardown(): Promise<void> {
  // Only tear down what the suite started (a reused stack keeps running). The project is the suite's own,
  // so its database volume goes with it; a project named like the development stack keeps its volume.
  if (!existsSync(STARTED_MARKER)) {
    // A stack that was already running keeps running, without the Redis service the suite added to it.
    if (existsSync(REDIS_MARKER)) {
      console.log("[e2e] Removing the Redis service the suite added …");
      compose(["rm", "--stop", "--force", "redis"], { inherit: true });
      rmSync(REDIS_MARKER, { force: true });
    }
    return;
  }
  rmSync(REDIS_MARKER, { force: true });
  const dropVolume = PROJECT !== "hypatia";
  console.log(`[e2e] Stopping the stack: docker compose -p ${PROJECT} down${dropVolume ? " -v" : ""} …`);
  compose(["down", ...(dropVolume ? ["-v"] : [])], { inherit: true });
  rmSync(STARTED_MARKER, { force: true });
}
