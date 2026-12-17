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
import de.bluecolored.bluemap.common.config.MapConfig;
import de.bluecolored.bluemap.core.map.BmMap;
import de.bluecolored.bluemap.core.map.renderstate.TileState;
import de.bluecolored.bluemap.core.resources.pack.PackVersion;
import de.bluecolored.bluemap.core.resources.pack.resourcepack.ResourcePack;
import de.bluecolored.bluemap.core.storage.compression.Compression;
import de.bluecolored.bluemap.core.storage.GridStorage;
import de.bluecolored.bluemap.core.storage.OutputStreamAction;
import de.bluecolored.bluemap.core.storage.file.FileGridStorage;
import de.bluecolored.bluemap.core.storage.file.FileMapStorage;
import de.bluecolored.bluemap.core.util.Grid;
import de.bluecolored.bluemap.core.world.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests which tiles a region-update renders when chunks are re-saved, with and without a change of their content-hash.
 * The world is one region (0, 0) of fake chunks; rendering itself is skipped by the map's tile-filter.
 */
public class WorldRegionUpdateTaskTest {

    private static final Grid CHUNK_GRID = new Grid(16);
    private static final Grid REGION_GRID = new Grid(32).multiply(CHUNK_GRID);

    @TempDir Path dir;

    private final Map<Vector2i, TestChunk> chunks = new HashMap<>();
    private final Set<Vector2i> rendered = new HashSet<>();
    private Consumer<Vector2i> onRender = tile -> {};
    private long minInhabitedTime = 0;
    private int minInhabitedTimeRadius = 0;
    private BmMap map;
    private boolean failChunkStateWrites;
    private int failedChunkStateWrites;

    @Test
    public void testReSavedChunks() throws Exception {
        createMap();
        assertEquals(tiles(chunk -> true), update(), "first update renders everything");
        chunks((x, z) -> true, c -> c.timestamp++);
        assertEquals(tiles(chunk -> true), update(), "first re-save: no content-hashes known yet");

        chunks((x, z) -> true, c -> c.timestamp++);
        assertEquals(tiles(this::outsideRegion), update(), "re-saved without a change: only border tiles render");
        assertEquals(1024, chunks.values().stream().mapToInt(c -> c.hashed).sum(), "each re-saved chunk is hashed once");

        assertEquals(Set.of(), update(), "nothing changed");
        assertEquals(0, chunks.values().stream().mapToInt(c -> c.hashed).sum(), "unchanged chunks are not hashed");

        chunks((x, z) -> x == 10 && z == 10, c -> { c.timestamp++; c.contentHash = 2; });
        assertEquals(tiles(chunk -> chunk.equals(new Vector2i(10, 10))), update(), "a changed chunk renders its tiles");
    }

    @Test
    public void testMinInhabitedTime() throws Exception {
        minInhabitedTime = 1;
        createMap();
        chunks((x, z) -> x == 16 && z == 16, c -> c.inhabitedTime = 5);
        Set<Vector2i> inhabited = tiles(chunk -> chunk.equals(new Vector2i(16, 16)));
        assertEquals(inhabited, update(), "only tiles with an inhabited chunk render");
        chunks((x, z) -> true, c -> c.timestamp++);
        update(); // stores the content-hashes

        chunks((x, z) -> x == 16 && z == 16, c -> { c.timestamp++; c.inhabitedTime = 10; });
        assertEquals(Set.of(), update(), "more inhabited-time changes nothing");

        // e.g. a chunk restored from a backup: its tiles are no longer inhabited and need to be removed
        chunks((x, z) -> x == 16 && z == 16, c -> { c.timestamp++; c.inhabitedTime = 0; });
        update();
        for (Vector2i tile : inhabited)
            assertEquals(TileState.LOW_INHABITED_TIME, map.getMapTileState().get(tile.getX(), tile.getY()).getState());
    }

    @Test
    public void testMinInhabitedTimeRadius() throws Exception {
        minInhabitedTimeRadius = 1;
        createMap();
        update();
        chunks((x, z) -> true, c -> c.timestamp++);
        assertEquals(tiles(chunk -> true), update(), "the radius is not part of the hash: only timestamps count");
        assertEquals(0, chunks.values().stream().mapToInt(c -> c.hashed).sum());
    }

    @Test
    public void testCancelledUpdate() throws Exception {
        createMap();
        warmUp();

        // an update that renders from a changed chunk is cancelled after its first tile ...
        chunks((x, z) -> x == 10 && z == 10, c -> { c.timestamp++; c.contentHash = 2; });
        WorldRegionUpdateTask task = new WorldRegionUpdateTask(map, Vector2i.ZERO);
        task.doWork();
        task.cancel();

        // ... so when the chunk changes back, its tiles might still show the change
        chunks((x, z) -> x == 10 && z == 10, c -> { c.timestamp++; c.contentHash = 1; });
        assertEquals(tiles(chunk -> chunk.equals(new Vector2i(10, 10))), update());
    }

    @Test
    public void testSaveDuringTheUpdate() throws Exception {
        createMap();
        warmUp();

        // the chunk is saved again while its tiles render, so they might show that newer save ...
        chunks((x, z) -> x == 10 && z == 10, c -> { c.timestamp++; c.contentHash = 2; });
        onRender = tile -> chunks((x, z) -> x == 10 && z == 10, c -> { c.timestamp = 103; c.contentHash = 3; });
        update();
        onRender = tile -> {};

        // ... and need to render when the chunk changes back to what the update hashed
        chunks((x, z) -> x == 10 && z == 10, c -> { c.timestamp++; c.contentHash = 2; });
        assertEquals(tiles(chunk -> chunk.equals(new Vector2i(10, 10))), update());
    }

    @Test
    public void testSaveInTheSecondOfTheUpdate() throws Exception {
        createMap();
        warmUp();

        // a timestamp in the second of the update (or later) might belong to a newer save than the one hashed
        int now = (int) (System.currentTimeMillis() / 1000);
        chunks((x, z) -> x == 10 && z == 10, c -> c.timestamp = now + 1000);
        chunks((x, z) -> x == 20 && z == 20, c -> c.timestamp = 101);
        assertEquals(Set.of(), update());

        chunks((x, z) -> x == 10 && z == 10 || x == 20 && z == 20, c -> c.timestamp++);
        assertEquals(tiles(chunk -> chunk.equals(new Vector2i(10, 10))), update());
    }

    @Test
    public void testForcedUpdate() throws Exception {
        createMap();
        warmUp();

        assertEquals(tiles(chunk -> true), update(TileUpdateStrategy.FORCE_ALL));
        chunks((x, z) -> true, c -> c.timestamp++);
        assertEquals(tiles(this::outsideRegion), update(), "a forced update keeps the hashes of unchanged chunks");

        chunks((x, z) -> true, c -> c.timestamp++);
        assertEquals(tiles(chunk -> true), update(TileUpdateStrategy.FORCE_ALL));
        assertEquals(0, chunks.values().stream().mapToInt(c -> c.hashed).sum(), "a forced update hashes nothing");
    }

    @Test
    public void testChunkDeletedDuringTheUpdate() throws Exception {
        checkDeletedChunkRestoration(true);
    }

    @Test
    public void testChunkRestoredWithOriginalTimestamp() throws Exception {
        checkDeletedChunkRestoration(false);
    }

    private void checkDeletedChunkRestoration(boolean changeTimestamp) throws Exception {
        createMap();
        warmUp();
        Vector2i target = new Vector2i(10, 10);
        TestChunk chunk = chunks.get(target);
        chunk.timestamp++;
        // An unrelated change makes the tile render after the target's hash was read.
        chunks((x, z) -> x == 11 && z == 10, c -> { c.timestamp++; c.contentHash = 2; });
        onRender = tile -> chunks.remove(target);
        update();
        onRender = tile -> {};
        assertEquals(0, map.getMapChunkState().getContentHash(10, 10), "unlisted chunks cannot retain a content-hash");

        chunks.put(target, chunk);
        if (changeTimestamp) chunk.timestamp++;
        assertEquals(tiles(target::equals), update(), "an identical restored chunk must redraw tiles rendered without it");
    }

    @Test
    public void testInvalidationWriteFailureStopsBeforeTiles() throws Exception {
        createMap();
        warmUp();
        map.save();
        int previousHash = map.getMapChunkState().getContentHash(10, 10);
        chunks((x, z) -> x == 10 && z == 10, c -> { c.timestamp++; c.contentHash = 2; });

        failChunkStateWrites = true;
        assertEquals(Set.of(), update(), "no tiles may change if the old disk hashes could not be invalidated");
        assertTrue(failedChunkStateWrites > 0, "the injected chunk-state write failure must be reached");
        map.getMapChunkState().reset(); // reopen the unchanged persisted state, as after a crash
        assertEquals(previousHash, map.getMapChunkState().getContentHash(10, 10));

        failChunkStateWrites = false;
        assertEquals(tiles(chunk -> chunk.equals(new Vector2i(10, 10))), update(), "explicit update after storage recovers");
    }

    @Test
    public void testContentHash() {
        TestChunk chunk = new TestChunk();
        chunk.contentHash = 5;
        assertEquals(~5, WorldRegionUpdateTask.contentHash(chunk, 0));
        assertEquals(5, WorldRegionUpdateTask.contentHash(chunk, 1));
        chunk.contentHash = 0;
        assertEquals(0, WorldRegionUpdateTask.contentHash(chunk, 0), "unknown stays unknown");
        chunk.contentHash = -1;
        assertEquals(0, WorldRegionUpdateTask.contentHash(chunk, 0), "becomes unknown");
    }

    private void createMap() throws Exception {
        for (int x = 0; x < 32; x++)
            for (int z = 0; z < 32; z++)
                chunks.put(new Vector2i(x, z), new TestChunk());

        MapConfig settings = new MapConfig() {
            @Override public long getMinInhabitedTime() { return minInhabitedTime; }
            @Override public int getMinInhabitedTimeRadius() { return minInhabitedTimeRadius; }
        };
        FileMapStorage storage = new FileMapStorage(dir.resolve("test"), Compression.NONE, false) {
            private final GridStorage chunkState = new FileGridStorage(dir.resolve("test/rstate"), ".chunks.dat", Compression.GZIP, false) {
                @Override
                public <T extends Throwable> void write(int x, int z, OutputStreamAction<T> action) throws T, IOException {
                    if (failChunkStateWrites) {
                        failedChunkStateWrites++;
                        throw new IOException("Injected chunk-state write failure");
                    }
                    super.write(x, z, action);
                }
            };
            @Override public GridStorage chunkState() { return chunkState; }
        };
        map = new BmMap("test", "test", new TestWorld(), storage,
                new ResourcePack(new PackVersion(0, 0)), settings);
        map.setTileFilter(tile -> {
            rendered.add(tile);
            onRender.accept(tile);
            return false;
        });
    }

    @AfterEach
    public void save() {
        if (map != null) map.save(); // instead of the debounced save, which might run after the temp-dir is deleted
    }

    /** renders everything and stores a content-hash for every chunk */
    private void warmUp() {
        update();
        chunks((x, z) -> true, c -> c.timestamp++);
        update();
    }

    private Set<Vector2i> update() {
        return update(TileUpdateStrategy.FORCE_NONE);
    }

    private Set<Vector2i> update(TileUpdateStrategy force) {
        chunks.values().forEach(c -> c.hashed = 0);
        rendered.clear();
        WorldRegionUpdateTask task = new WorldRegionUpdateTask(map, Vector2i.ZERO, force);
        while (task.hasMoreWork()) task.doWork();
        return new HashSet<>(rendered);
    }

    private void chunks(ChunkFilter filter, Consumer<TestChunk> change) {
        chunks.forEach((pos, chunk) -> { if (filter.test(pos.getX(), pos.getY())) change.accept(chunk); });
    }

    /** the tiles of region (0, 0) that read at least one chunk matching the filter */
    private Set<Vector2i> tiles(Predicate<Vector2i> chunkFilter) {
        Grid tileGrid = map.getHiresModelManager().getTileGrid();
        Vector2i min = REGION_GRID.getCellMin(Vector2i.ZERO, tileGrid), max = REGION_GRID.getCellMax(Vector2i.ZERO, tileGrid);
        Set<Vector2i> tiles = new HashSet<>();
        for (int x = min.getX(); x <= max.getX(); x++) {
            for (int z = min.getY(); z <= max.getY(); z++) {
                Vector2i tile = new Vector2i(x, z);
                Vector2i chunkMin = tileGrid.getCellMin(tile, CHUNK_GRID), chunkMax = tileGrid.getCellMax(tile, CHUNK_GRID);
                for (int cx = chunkMin.getX(); cx <= chunkMax.getX(); cx++)
                    for (int cz = chunkMin.getY(); cz <= chunkMax.getY(); cz++)
                        if (chunkFilter.test(new Vector2i(cx, cz))) tiles.add(tile);
            }
        }
        return tiles;
    }

    private boolean outsideRegion(Vector2i chunk) {
        return !chunks.containsKey(chunk);
    }

    private interface ChunkFilter {
        boolean test(int x, int z);
    }

    private static class TestChunk implements Chunk {
        int timestamp = 100, contentHash = 1, hashed;
        long inhabitedTime = 0;

        @Override public boolean isGenerated() { return true; }
        @Override public boolean hasLightData() { return true; }
        @Override public long getInhabitedTime() { return inhabitedTime; }
        @Override public int getContentHash() { hashed++; return contentHash; }
    }

    private class TestWorld implements World {
        private final TestChunk outside = new TestChunk();

        @Override public String getId() { return "test"; }
        @Override public DimensionType getDimensionType() { return DimensionType.OVERWORLD; }
        @Override public Grid getChunkGrid() { return CHUNK_GRID; }
        @Override public Grid getRegionGrid() { return REGION_GRID; }
        @Override public Chunk getChunkAtBlock(int x, int z) { return getChunk(x >> 4, z >> 4); }
        @Override public Chunk getChunk(int x, int z) { return chunks.getOrDefault(new Vector2i(x, z), outside); }
        @Override public Collection<Vector2i> listRegions() { return List.of(Vector2i.ZERO); }
        @Override public void preloadRegionChunks(int x, int z, Predicate<Vector2i> chunkFilter) {}
        @Override public void invalidateChunkCache() {}
        @Override public void invalidateChunkCache(int x, int z) {}
        @Override public void iterateEntities(int minX, int minZ, int maxX, int maxZ, Consumer<Entity> entityConsumer) {}

        @Override
        public Region<Chunk> getRegion(int x, int z) {
            return new Region<>() {
                @Override
                public void iterateAllChunks(ChunkConsumer<Chunk> consumer) {
                    chunks.forEach((pos, chunk) -> consumer.filter(pos.getX(), pos.getY(), chunk.timestamp));
                }
                @Override public Chunk emptyChunk() { return Chunk.EMPTY_CHUNK; }
                @Override public boolean exists() { return true; }
            };
        }
    }

}
