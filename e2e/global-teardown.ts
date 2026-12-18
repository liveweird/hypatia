import { existsSync, rmSync } from "node:fs";
import { PG_TLS_MARKER, REDIS_MARKER, STARTED_MARKER } from "./global-setup";
import { compose, PROJECT } from "./stack";

export default async function globalTeardown(): Promise<void> {
  // Only tear down what the suite started (a reused stack keeps running). The project is the suite's own,
  // so its database volume goes with it; a project named like the development stack keeps its volume.
  if (!existsSync(STARTED_MARKER)) {
    // A stack that was already running keeps running, without the Redis and PostgreSQL services the suite added to it.
    if (existsSync(REDIS_MARKER)) {
      console.log("[e2e] Removing the Redis service the suite added …");
      compose(["rm", "--stop", "--force", "redis"], { inherit: true });
      rmSync(REDIS_MARKER, { force: true });
    }
    if (existsSync(PG_TLS_MARKER)) {
      console.log("[e2e] Removing the PostgreSQL with TLS the suite added …");
      compose(["rm", "--stop", "--force", "postgres-tls"], { inherit: true });
      rmSync(PG_TLS_MARKER, { force: true });
    }
    return;
  }
  rmSync(REDIS_MARKER, { force: true });
  rmSync(PG_TLS_MARKER, { force: true });
  const dropVolume = PROJECT !== "hypatia";
  console.log(`[e2e] Stopping the stack: docker compose -p ${PROJECT} down${dropVolume ? " -v" : ""} …`);
  compose(["down", ...(dropVolume ? ["-v"] : [])], { inherit: true });
  rmSync(STARTED_MARKER, { force: true });
}
