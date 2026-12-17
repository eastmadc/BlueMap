# Experimental chunk content hashing

This branch ports the reviewed Minecraft 26.4 content-hash implementation at
`451e7a96366d0e4c1fc9376b1a29ff81729e8ffe` onto upstream
`9ce8b3cee84662d8443629a150375189463b7ee1`, preserving its current API and renderer
changes. The changes here cover chunk hashing and recovery; quad packing and
viewer settings are integrated separately. No snow-culling changes are included.

Re-saved chunks often have unchanged visible content. This branch compares their
render-relevant content hashes before scheduling interior tiles again. Border
tiles, unknown hashes, forced updates, inhabited-time radius checks, and maps with
custom rendered entities retain the timestamp-based path. The map-specific
inhabited-time threshold is included in the decision. Cancellation and saves
during rendering invalidate the affected cached hashes. Recovery guards added after
review also discard hashes for chunks deleted during rendering and stop a task
before tile writes if cache invalidation cannot be saved. Failed saves remain
retryable and are retained across cache eviction; clean excess cache entries are
released after a save attempt. Deleted chunks also lose their cached timestamps
so restoring an identical backup is detected. After repairing a storage failure,
run `bluemap update <map>` again; the cancelled task is not guaranteed to retry
automatically.

The implementation uses a 32-bit hash: collisions can skip a required update.
Run `bluemap force-update <map>` after changing resource packs, render settings,
renderers, tile filters, or format versions. Those inputs are not a general cache
key. Chunk formats without a content-hash implementation keep the timestamp path.
New webapp/rewrite compatibility and universal resource-pack equivalence have not
been established.

## Build and checks

Use JDK 25 and the repository's Gradle wrapper:

```sh
git submodule update --init --recursive
./gradlew --no-daemon --configure-on-demand --max-workers=2 :core:check :common:check :paper:shadowJar
```

`Chunk_26_4Test` covers parsed chunk inputs; `WorldRegionUpdateTaskTest` covers
render decisions, borders, inhabited-time transitions, cancellation, saves during
updates, deleted/restored chunks, invalidation-write failures, and forced updates. The latter uses a fake world and skips geometry
rendering; it is not a full render acceptance test. `MapChunkStateTest` injects a
storage failure and checks that later cells still save and the failed cell retries.

Earlier isolated saved-world tests of the prototype at `33a4d722` compared four
maps across nine update/restart steps with forced-render truth. They measured
1,290 versus 1,688 tile renders, with 46,200 tile comparisons per arm. A separate
inhabited-time 1-to-0 test removed two populated tiles with stock and the fixed
prototype; removing the threshold bit retained those stale tiles. These are
historical bounded results, not fresh benchmarks or universal guarantees.
