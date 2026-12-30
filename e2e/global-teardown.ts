import { existsSync, readFileSync, rmSync } from "node:fs";
import { ADDED_SERVICES, markerOf, STARTED_BY, VOLUMES_WERE_THERE } from "./global-setup";
import { compose, containerOf, PROJECT } from "./stack";

export default async function globalTeardown(): Promise<void> {
  // Only tear down what the suite started (a reused stack keeps running). The project is the suite's own,
  // so its database volume goes with it; a project named like the development stack keeps its volume, and so does one that had a
  // database before this run.
  if (process.env[STARTED_BY] !== String(process.pid)) {
    // A stack that was already running keeps running, without the Redis and PostgreSQL services the suite added to it.
    for (const service of ADDED_SERVICES) {
      const marker = markerOf(service);
      if (!existsSync(marker)) continue;
      const added = readFileSync(marker, "utf8");
      if (added !== "" && containerOf(service) === added) {
        console.log(`[e2e] Removing the ${service} service the suite added …`);
        compose(["rm", "--stop", "--force", service], { inherit: true });
      }
      rmSync(marker, { force: true });
    }
    return;
  }
  for (const service of ADDED_SERVICES) rmSync(markerOf(service), { force: true });
  const dropVolume = PROJECT !== "hypatia" && !process.env[VOLUMES_WERE_THERE];
  console.log(`[e2e] Stopping the stack: docker compose -p ${PROJECT} down${dropVolume ? " -v" : ""} …`);
  compose(["down", ...(dropVolume ? ["-v"] : [])], { inherit: true });
  delete process.env[STARTED_BY];
}
