/*
 * This file is part of BlueMap, licensed under the MIT License (MIT).
 *
 * Copyright (c) Blue (Lukas Rieger) <https://bluecolored.de>
 * Copyright (c) contributors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package de.bluecolored.bluemap.common.rendermanager;

import com.flowpowered.math.vector.Vector2i;
import com.flowpowered.math.vector.Vector2l;
import de.bluecolored.bluemap.common.debug.DebugDump;
import de.bluecolored.bluemap.common.rendermanager.serialization.SerializableRenderTask;
import de.bluecolored.bluemap.core.logger.Logger;
import de.bluecolored.bluemap.core.map.BmMap;
import de.bluecolored.bluemap.core.map.renderstate.TileActionResolver.ActionAndNextState;
import de.bluecolored.bluemap.core.map.renderstate.TileActionResolver.BoundsSituation;
import de.bluecolored.bluemap.core.map.renderstate.TileInfoRegion;
import de.bluecolored.bluemap.core.map.renderstate.TileState;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.util.Key;
import de.bluecolored.bluemap.core.world.Chunk;
import de.bluecolored.bluemap.core.world.ChunkConsumer;
import lombok.AllArgsConstructor;
import lombok.Getter;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;

import static de.bluecolored.bluemap.core.map.renderstate.TileActionResolver.Action.DELETE;
import static de.bluecolored.bluemap.core.map.renderstate.TileActionResolver.Action.RENDER;

public final class WorldRegionUpdateTask implements MapRenderTask, SerializableRenderTask<WorldRegionUpdateTask, WorldRegionUpdateTask.Serialized> {

    @Getter private final BmMap map;
    @Getter private final Vector2i regionPos;
    @Getter private final TileUpdateStrategy force;

    private Grid regionGrid, chunkGrid, tileGrid;
    private Vector2i chunkMin, chunkMax, chunksSize;
    private Vector2i tileMin, tileMax, tileSize;

    private int[] chunkHashes, contentHashes;
    private int listedAt;
    private ActionAndNextState[] tileActions;

    private volatile int nextTileX, nextTileZ;
    private volatile int atWork;
    private volatile boolean completed, cancelled;

    // lazy cache of the last-updated timestamp for faster sorting
    private long regionLastUpdated = -1;

    public WorldRegionUpdateTask(BmMap map, Vector2i regionPos) {
        this(map, regionPos, false);
    }

    public WorldRegionUpdateTask(BmMap map, Vector2i regionPos, boolean force) {
        this(map, regionPos, TileUpdateStrategy.fixed(force));
    }

    public WorldRegionUpdateTask(BmMap map, Vector2i regionPos, TileUpdateStrategy force) {
        this.map = map;
        this.regionPos = regionPos;
        this.force = force;

        this.nextTileX = 0;
        this.nextTileZ = 0;

        this.atWork = 0;
        this.completed = false;
        this.cancelled = false;
    }

    private synchronized void init() {

        // calculate bounds
        this.regionGrid = map.getWorld().getRegionGrid();
        this.chunkGrid = map.getWorld().getChunkGrid();
        this.tileGrid = map.getHiresModelManager().getTileGrid();
        this.chunkMin = regionGrid.getCellMin(regionPos, chunkGrid);
        this.chunkMax = regionGrid.getCellMax(regionPos, chunkGrid);
        this.chunksSize = chunkMax.sub(chunkMin).add(1, 1);
        this.tileMin = regionGrid.getCellMin(regionPos, tileGrid);
        this.tileMax = regionGrid.getCellMax(regionPos, tileGrid);
        this.tileSize = tileMax.sub(tileMin).add(1, 1);

        // load chunk-hash array
        int chunkMaxCount = chunksSize.getX() * chunksSize.getY();
        listedAt = (int) (System.currentTimeMillis() / 1000);
        try {
            chunkHashes = new int[chunkMaxCount];
            map.getWorld().getRegion(regionPos.getX(), regionPos.getY())
                    .iterateAllChunks( (ChunkConsumer.ListOnly<Chunk>) (x, z, timestamp) -> {
                        chunkHashes[chunkIndex(
                                x - chunkMin.getX(),
                                z - chunkMin.getY()
                        )] = timestamp;
                        map.getWorld().invalidateChunkCache(x, z);
                    });
        } catch (IOException ex) {
            Logger.global.logError("Failed to load chunks for region " + regionPos, ex);
            cancel();
            return;
        }

        // a re-saved chunk only counts as changed if its content-hash changed too
        // (min-inhabited-time-radius reads chunks around the tile and rendered entities are not part of the hash, so
        // then only timestamps count; a forced update renders all tiles anyway)
        boolean useContentHash = !force.test(TileState.RENDERED) &&
                map.getMapSettings().getMinInhabitedTimeRadius() <= 0 &&
                map.getResourcePack().getEntityStates().keySet().stream()
                        .allMatch(key -> key.getNamespace().equals(Key.BLUEMAP_NAMESPACE));
        long minInhabitedTime = map.getMapSettings().getMinInhabitedTime();
        contentHashes = new int[chunkMaxCount];
        for (int x = 0; x < chunksSize.getX(); x++) {
            for (int z = 0; z < chunksSize.getY(); z++) {
                int chunkX = chunkMin.getX() + x, chunkZ = chunkMin.getY() + z, i = chunkIndex(x, z);
                int lastHash = map.getMapChunkState().get(chunkX, chunkZ);
                if (chunkHashes[i] == lastHash)
                    contentHashes[i] = map.getMapChunkState().getContentHash(chunkX, chunkZ);
                else if (useContentHash && chunkHashes[i] != 0 && lastHash != 0) {
                    try {
                        contentHashes[i] = contentHash(map.getWorld().getChunk(chunkX, chunkZ), minInhabitedTime);
                    } catch (RuntimeException ex) { // stays 0 (unknown), so the timestamp decides
                        Logger.global.logDebug("Failed to hash chunk %d, %d: %s".formatted(chunkX, chunkZ, ex));
                    }
                }
            }
        }

        // check tile actions
        int tileMaxCount = tileSize.getX() * tileSize.getY();
        int tileRenderCount = 0;
        int tileDeleteCount = 0;
        tileActions = new ActionAndNextState[tileMaxCount];
        for (int x = 0; x < tileSize.getX(); x++) {
            for (int z = 0; z < tileSize.getY(); z++) {
                Vector2i tile = new Vector2i(tileMin.getX() + x, tileMin.getY() + z);
                TileState tileState = map.getMapTileState().get(tile.getX(), tile.getY()).getState();

                int tileIndex = tileIndex(x, z);
                tileActions[tileIndex] = tileState.findActionAndNextState(
                        force.test(tileState) || checkChunksHaveChanges(tile,
                                tileState == TileState.RENDERED || tileState == TileState.RENDERED_EDGE),
                        checkTileBounds(tile)
                );

                if (tileActions[tileIndex].action() == RENDER)
                    tileRenderCount++;
                if (tileActions[tileIndex].action() == DELETE)
                    tileDeleteCount++;
            }
        }

        // until complete() stores what these tiles get rendered from, no later task (after a cancel or crash) may skip
        // a tile that reads the same chunks
        for (int x = 0; x < tileSize.getX(); x++) {
            for (int z = 0; z < tileSize.getY(); z++) {
                if (tileActions[tileIndex(x, z)].action() != RENDER) continue;
                int tileX = tileMin.getX() + x, tileZ = tileMin.getY() + z;
                for (int chunkX = Math.max(tileGrid.getCellMinX(tileX, chunkGrid), chunkMin.getX()); chunkX <= Math.min(tileGrid.getCellMaxX(tileX, chunkGrid), chunkMax.getX()); chunkX++)
                    for (int chunkZ = Math.max(tileGrid.getCellMinY(tileZ, chunkGrid), chunkMin.getY()); chunkZ <= Math.min(tileGrid.getCellMaxY(tileZ, chunkGrid), chunkMax.getY()); chunkZ++)
                        map.getMapChunkState().clearContentHash(chunkX, chunkZ);
            }
        }
        // Do not write tiles while a failed invalidation could leave reusable hashes on disk after a crash.
        if (tileRenderCount > 0 && !map.getMapChunkState().trySave()) {
            cancel();
            return;
        }

        if (tileRenderCount >= tileMaxCount * 0.75)
            map.getWorld().preloadRegionChunks(regionPos.getX(), regionPos.getY());

        if (tileRenderCount + tileDeleteCount == 0) {
            completed = true;
            complete();
        }

    }

    @Override
    public void doWork() {
        if (cancelled || completed) return;

        int tileX, tileZ;

        synchronized (this) {
            if (cancelled || completed) return;

            tileX = nextTileX;
            tileZ = nextTileZ;

            if (tileX == 0 && tileZ == 0) {
                init();
                if (cancelled || completed) return;
            }

            nextTileX = tileX + 1;
            if (nextTileX >= tileSize.getX()) {
                nextTileZ = tileZ + 1;
                nextTileX = 0;
            }
            if (nextTileZ >= tileSize.getY()) {
                completed = true;
            }

            this.atWork++;
        }

        processTile(tileX, tileZ);

        synchronized (this) {
            this.atWork--;

            if (atWork <= 0 && completed && !cancelled) {
                complete();
            }
        }
    }

    private void processTile(int x, int z) {
        Vector2i tile = new Vector2i(tileMin.getX() + x, tileMin.getY() + z);
        ActionAndNextState action = tileActions[tileIndex(x, z)];
        TileState resultState = TileState.RENDER_ERROR;

        try {

            resultState = switch (action.action()) {

                case NONE -> action.state();

                case RENDER -> {
                    TileState failedState = checkTileRenderPreconditions(tile);
                    if (failedState != null){
                        map.unrenderTile(tile);
                        yield failedState;
                    }

                    map.renderTile(tile);
                    yield action.state();
                }

                case DELETE -> {
                    map.unrenderTile(tile);
                    yield action.state();
                }

            };

        } catch (Exception ex) {

            Logger.global.logError("Error while processing map-tile " + tile + " for map '" + map.getId() + "'", ex);

        } finally {

            // mark tile with new state
            map.getMapTileState().set(tile.getX(), tile.getY(), new TileInfoRegion.TileInfo(
                    (int) (System.currentTimeMillis() / 1000),
                    resultState
            ));

        }

    }

    private synchronized void complete() {

        // save chunk-hashes
        if (chunkHashes != null) {
            // a chunk saved again during this task may have been rendered from that newer save: forget its content-hash
            // (timestamps are in seconds, so a save in the second the region was listed counts as saved again)
            // Missing chunks stay unknown: tiles may have rendered while those chunks were absent.
            int[] retainedHashes = new int[contentHashes.length];
            boolean[] stillPresent = new boolean[contentHashes.length];
            try {
                map.getWorld().getRegion(regionPos.getX(), regionPos.getY())
                        .iterateAllChunks( (ChunkConsumer.ListOnly<Chunk>) (x, z, timestamp) -> {
                            int i = chunkIndex(x - chunkMin.getX(), z - chunkMin.getY());
                            stillPresent[i] = true;
                            if (timestamp == chunkHashes[i] && timestamp < listedAt) retainedHashes[i] = contentHashes[i];
                        });
            } catch (IOException ex) {
                Arrays.fill(retainedHashes, 0);
                Arrays.fill(stillPresent, false);
            }
            contentHashes = retainedHashes;

            for (int x = 0; x < chunksSize.getX(); x++) {
                for (int z = 0; z < chunksSize.getY(); z++) {
                    int i = chunkIndex(x, z);
                    // Clear the timestamp too: an identical backup may restore the original timestamp.
                    int timestamp = stillPresent[i] ? chunkHashes[i] : 0;
                    map.getMapChunkState().set(chunkMin.getX() + x, chunkMin.getY() + z, timestamp, contentHashes[i]);
                }
            }
            chunkHashes = null;
            contentHashes = null;
        }

        // update region last updated time
        if (map.getWorld().getRegion(regionPos.getX(), regionPos.getY()).exists()) {
            map.getMapRegionState().set(regionPos.getX(), regionPos.getY(), (int) (System.currentTimeMillis() / 1000));
        } else {
            map.getMapRegionState().delete(regionPos.getX(), regionPos.getY());
        }

        // clear tile-actions
        tileActions = null;

        // request a (debounced) map save
        map.saveDebounced();
    }

    @Override
    @DebugDump
    public synchronized boolean hasMoreWork() {
        return !completed && !cancelled;
    }

    @Override
    @DebugDump
    public double estimateProgress() {
        if (tileSize == null) return 0;
        return Math.min((double) (nextTileZ * tileSize.getX() + nextTileX) / (tileSize.getX() * tileSize.getY()), 1);
    }

    @Override
    public void cancel() {
        this.cancelled = true;
    }

    @Override
    public String getDescription() {
        return "updating region %s".formatted(regionPos);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        WorldRegionUpdateTask that = (WorldRegionUpdateTask) o;
        return force == that.force && map.getId().equals(that.map.getId()) && regionPos.equals(that.regionPos);
    }

    @Override
    public int hashCode() {
        return regionPos.hashCode();
    }

    private int chunkIndex(int x, int z) {
        return z * chunksSize.getX() + x;
    }

    private int tileIndex(int x, int z) {
        return z * tileSize.getX() + x;
    }

    /**
     * @param useContentHashes whether a re-saved chunk with an unchanged content-hash counts as unchanged; only safe for
     *                         a tile that is currently rendered from the stored chunk-state
     */
    private boolean checkChunksHaveChanges(Vector2i tile, boolean useContentHashes) {
        int     minX = tileGrid.getCellMinX(tile.getX(), chunkGrid),
                maxX = tileGrid.getCellMaxX(tile.getX(), chunkGrid),
                minZ = tileGrid.getCellMinY(tile.getY(), chunkGrid),
                maxZ = tileGrid.getCellMaxY(tile.getY(), chunkGrid);

        // a tile on the region border also reads chunks of the neighbouring region, which can render it from data
        // newer than this region's chunk-state, so border tiles only go by timestamps
        useContentHashes &= minX >= chunkMin.getX() && maxX <= chunkMax.getX() && minZ >= chunkMin.getY() && maxZ <= chunkMax.getY();

        for (int chunkX = minX; chunkX <= maxX; chunkX++) {
            for (int chunkZ = minZ; chunkZ <= maxZ; chunkZ++) {
                int dx = chunkX - chunkMin.getX();
                int dz = chunkZ - chunkMin.getY();

                // only check hash for chunks inside the current region
                if (
                        chunkX >= chunkMin.getX() && chunkX <= chunkMax.getX() &&
                        chunkZ >= chunkMin.getY() && chunkZ <= chunkMax.getY()
                ) {
                    int i = chunkIndex(dx, dz);
                    if (
                            chunkHashes[i] != map.getMapChunkState().get(chunkX, chunkZ) && (
                                    !useContentHashes || contentHashes[i] == 0 ||
                                    contentHashes[i] != map.getMapChunkState().getContentHash(chunkX, chunkZ)
                            )
                    ) return true;
                }
            }
        }

        return false;
    }

    /**
     * The chunk's content-hash, including whether the chunk passes min-inhabited-time, because that decides if a tile
     * renders at all. (Not part of {@link Chunk#getContentHash()}, which is cached and shared by all maps of the world.)
     */
    static int contentHash(Chunk chunk, long minInhabitedTime) {
        int hash = chunk.getContentHash();
        if (hash != 0 && chunk.getInhabitedTime() >= minInhabitedTime) hash = ~hash; // ~(-1) == 0 just means unknown
        return hash;
    }

    private BoundsSituation checkTileBounds(Vector2i tile) {
        boolean isInsideBounds = map.getMapSettings().isInsideRenderBoundaries(tile, tileGrid, true);
        if (!isInsideBounds) return BoundsSituation.OUTSIDE;

        boolean isFullyInsideBounds = map.getMapSettings().isInsideRenderBoundaries(tile, tileGrid, false);
        return isFullyInsideBounds ? BoundsSituation.INSIDE : BoundsSituation.EDGE;
    }

    private @Nullable TileState checkTileRenderPreconditions(Vector2i tile) {
        boolean chunksAreGenerated = false;
        boolean chunksAreInhabited = false;

        long minInhabitedTime = map.getMapSettings().getMinInhabitedTime();
        int minInhabitedTimeRadius = map.getMapSettings().getMinInhabitedTimeRadius();
        boolean requireLight = !map.getMapSettings().isIgnoreMissingLightData();

        int     minX = tileGrid.getCellMinX(tile.getX(), chunkGrid),
                maxX = tileGrid.getCellMaxX(tile.getX(), chunkGrid),
                minZ = tileGrid.getCellMinY(tile.getY(), chunkGrid),
                maxZ = tileGrid.getCellMaxY(tile.getY(), chunkGrid);

        for (int chunkX = minX; chunkX <= maxX; chunkX++) {
            for (int chunkZ = minZ; chunkZ <= maxZ; chunkZ++) {
                Chunk chunk = map.getWorld().getChunk(chunkX, chunkZ);
                if (chunk == Chunk.ERRORED_CHUNK) return TileState.CHUNK_ERROR;
                if (requireLight) {
                    if (!chunk.isGenerated()) return TileState.NOT_GENERATED;
                    if (!chunk.hasLightData()) return TileState.MISSING_LIGHT;
                }
                if (chunk.isGenerated()) chunksAreGenerated = true;
                if (chunk.getInhabitedTime() >= minInhabitedTime) chunksAreInhabited = true;
            }
        }

        if (!chunksAreGenerated) return TileState.NOT_GENERATED;

        // second pass for increased inhabited-time-radius
        if (!chunksAreInhabited && minInhabitedTimeRadius > 0) {
            inhabitedRadiusCheck:
            for (int chunkX = minX - minInhabitedTimeRadius; chunkX <= maxX + minInhabitedTimeRadius; chunkX++) {
                for (int chunkZ = minZ - minInhabitedTimeRadius; chunkZ <= maxZ + minInhabitedTimeRadius; chunkZ++) {
                    Chunk chunk = map.getWorld().getChunk(chunkX, chunkZ);
                    if (chunk.getInhabitedTime() >= minInhabitedTime) {
                        chunksAreInhabited = true;
                        break inhabitedRadiusCheck;
                    }
                }
            }
        }

        return chunksAreInhabited ? null : TileState.LOW_INHABITED_TIME;
    }

    private long getRegionLastUpdated() {
        if (regionLastUpdated == -1) {
            Vector2i regionPos = getRegionPos();
            regionLastUpdated = map.getMapRegionState().get(regionPos.getX(), regionPos.getY());
        }

        return regionLastUpdated;
    }

    public static Comparator<WorldRegionUpdateTask> regionLastUpdatedComparator(final Comparator<WorldRegionUpdateTask> fallbackComparator) {
        return (task1, task2) -> {
            long task1Modified = task1.getRegionLastUpdated();
            long task2Modified = task2.getRegionLastUpdated();
            return task1Modified != task2Modified ?
                    Long.signum(task1Modified - task2Modified) :
                    fallbackComparator.compare(task1, task2);
        };
    }

    public static Comparator<WorldRegionUpdateTask> defaultComparator(final Vector2i centerRegion) {
        return (task1, task2) -> {
            // use long to compare to avoid overflow (comparison uses distanceSquared)
            Vector2l task1Rel = new Vector2l(task1.regionPos.getX() - centerRegion.getX(), task1.regionPos.getY() - centerRegion.getY());
            Vector2l task2Rel = new Vector2l(task2.regionPos.getX() - centerRegion.getX(), task2.regionPos.getY() - centerRegion.getY());
            return compareVec2L(task1Rel, task2Rel);
        };
    }

    /**
     * Comparison method that doesn't overflow that easily
     */
    private static int compareVec2L(Vector2l v1, Vector2l v2) {
        return Long.signum(v1.lengthSquared() - v2.lengthSquared());
    }

    @Override
    public Serialized serialize() {
        return new Serialized(map, regionPos, force);
    }

    @AllArgsConstructor
    public static class Serialized implements SerializableRenderTask.Serialized<WorldRegionUpdateTask> {

        private BmMap map;
        private Vector2i regionPos;
        private TileUpdateStrategy force;

        public WorldRegionUpdateTask deserialize() {
            return new WorldRegionUpdateTask(map, regionPos, force);
        }

    }

}
