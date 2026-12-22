#!/usr/bin/env bash
# Hands the Gradle downloads of this machine to the Docker build (the CI "image" and "e2e" jobs).
#
# A GitHub machine now and then cannot fetch Gradle's plugins from inside `docker build`. The runner's Gradle cache (restored by
# setup-java, filled by the `backend` job) already holds the plugins and the dependencies, so they are copied into
# docker/gradle-seed/, which the Dockerfile copies into the build's Gradle home.
#
#   - Nothing here is trusted. The Docker build verifies every artifact against gradle/verification-metadata.xml as it always does,
#     so a changed file in the copy fails the build. What the copy lacks is downloaded as usual (a cache that missed is no failure).
#   - Only caches/modules-2 is copied (artifacts and their metadata). NEVER the wrapper's distribution (wrapper/dists): the wrapper
#     trusts an extracted distribution it finds there and checks distributionSha256Sum only when it downloads, so a copy would
#     bypass that checksum. The build downloads the distribution itself, as always.
#   - Without this script the folder holds only its .gitkeep: a plain `docker compose up --build` downloads everything.
#
# Usage: bash .github/scripts/gradle-seed.sh   (GRADLE_USER_HOME overrides ~/.gradle)
set -euo pipefail

home="${GRADLE_USER_HOME:-$HOME/.gradle}"
seed="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/docker/gradle-seed"

mkdir -p "$seed"
# Start from nothing but the .gitkeep, so a second run never mixes two caches.
find "$seed" -mindepth 1 ! -name .gitkeep -delete

if [ -d "$home/caches/modules-2" ]; then
  mkdir -p "$seed/caches"
  cp -a "$home/caches/modules-2" "$seed/caches/modules-2"
  echo "Gradle seed: caches/modules-2 ($(du -sh "$seed/caches/modules-2" | cut -f1))"
else
  echo "Gradle seed: no caches/modules-2 in $home (the build downloads what it needs)"
fi
