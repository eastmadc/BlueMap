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
package de.bluecolored.bluemap.core.world.mca.chunk;

import de.bluecolored.bluemap.core.logger.Logger;
import de.bluecolored.bluemap.core.util.Key;
import de.bluecolored.bluemap.core.world.BlockEntity;
import de.bluecolored.bluemap.core.world.BlockState;
import de.bluecolored.bluemap.core.world.DimensionType;
import de.bluecolored.bluemap.core.world.LightData;
import de.bluecolored.bluemap.core.world.biome.Biome;
import de.bluecolored.bluemap.core.world.mca.MCAUtil;
import de.bluecolored.bluemap.core.world.mca.MCAWorld;
import de.bluecolored.bluemap.core.world.mca.PackedIntArrayAccess;
import de.bluecolored.bluemap.core.world.mca.data.LenientBlockEntityArrayDeserializer;
import de.bluecolored.bluenbt.NBTDeserializer;
import de.bluecolored.bluenbt.NBTName;
import lombok.Getter;
import org.jetbrains.annotations.Nullable;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

import static de.bluecolored.bluemap.core.world.mca.MCAUtil.ceilLog2;
import static de.bluecolored.bluemap.core.world.mca.MCAUtil.chunkIndex16;
import static de.bluecolored.bluemap.core.world.mca.MCAUtil.linearIndex16;

/**
 * Changes from {@link Chunk_1_18}:
 * <ul>
 *     <li>Status -> status</li>
 *     <li>Biomes now use linearIndex16 instead of linearIndex4</li>
 * </ul>
 */
@SuppressWarnings("DuplicatedCode")
public class Chunk_26_4 extends MCAChunk {

    private static final Key STATUS_EMPTY = new Key("minecraft", "empty");
    private static final Key STATUS_FULL = new Key("minecraft", "full");

    private final boolean generated;
    private final boolean hasLightData;
    private final long inhabitedTime;

    private final int skyLight;
    private final int worldMinY;

    private final boolean hasWorldSurfaceHeights;
    private final PackedIntArrayAccess worldSurfaceHeights;
    private final boolean hasOceanFloorHeights;
    private final PackedIntArrayAccess oceanFloorHeights;

    private final Section[] sections;
    private final int sectionMin, sectionMax;

    private final Map<Long, BlockEntity> blockEntities;

    private final Data data;
    private int contentHash;

    public Chunk_26_4(MCAWorld world, Data data) {
        super(world, data);
        this.data = data;

        this.generated = !STATUS_EMPTY.equals(data.status);
        this.hasLightData = STATUS_FULL.equals(data.status);
        this.inhabitedTime = data.inhabitedTime;

        DimensionType dimensionType = getWorld().getDimensionType();
        this.worldMinY = dimensionType.getMinY();
        this.skyLight = dimensionType.hasSkylight() ? 15 : 0;

        int worldHeight = dimensionType.getHeight();
        int bitsPerHeightmapElement = ceilLog2(worldHeight + 1);

        this.worldSurfaceHeights = new PackedIntArrayAccess(bitsPerHeightmapElement, data.heightmaps.worldSurface);
        this.oceanFloorHeights = new PackedIntArrayAccess(bitsPerHeightmapElement, data.heightmaps.oceanFloor);

        this.hasWorldSurfaceHeights = this.worldSurfaceHeights.isCorrectSize(VALUES_PER_HEIGHTMAP);
        this.hasOceanFloorHeights = this.oceanFloorHeights.isCorrectSize(VALUES_PER_HEIGHTMAP);

        SectionData[] sectionsData = data.sections;
        if (sectionsData != null && sectionsData.length > 0) {
            int min = Integer.MAX_VALUE;
            int max = Integer.MIN_VALUE;

            // find section min/max y
            for (SectionData sectionData : sectionsData) {
                int y = sectionData.getY();
                if (min > y) min = y;
                if (max < y) max = y;
            }

            // load sections into ordered array
            this.sections = new Section[1 + max - min];
            for (SectionData sectionData : sectionsData) {
                Section section = new Section(getWorld(), sectionData);
                int y = section.getSectionY();

                if (min > y) min = y;
                if (max < y) max = y;

                this.sections[section.sectionY - min] = section;
            }

            this.sectionMin = min;
            this.sectionMax = max;
        } else {
            this.sections = new Section[0];
            this.sectionMin = 0;
            this.sectionMax = 0;
        }

        // load block-entities
        this.blockEntities = new HashMap<>(data.blockEntities.length);
        for (int i = 0; i < data.blockEntities.length; i++) {
            BlockEntity be = data.blockEntities[i];
            if (be == null) continue;

            blockEntities.put(chunkIndex16(be.getX(), be.getY(), be.getZ()), be);
        }
    }

    @Override
    public boolean isGenerated() {
        return generated;
    }

    @Override
    public boolean hasLightData() {
        return hasLightData;
    }

    @Override
    public long getInhabitedTime() {
        return inhabitedTime;
    }

    @Override
    public BlockState getBlockState(int x, int y, int z) {
        Section section = getSection(y >> 4);
        if (section == null) return BlockState.AIR;

        return section.getBlockState(x, y, z);
    }

    @Override
    public Biome getBiome(int x, int y, int z) {
        Section section = getSection(y >> 4);
        if (section == null) return Biome.DEFAULT;

        return section.getBiome(x, y, z);
    }

    @Override
    public LightData getLightData(int x, int y, int z, LightData target) {
        if (!hasLightData) return target.set(skyLight, 0);

        int sectionY = y >> 4;
        Section section = getSection(sectionY);
        if (section == null) return (sectionY < sectionMin) ? target.set(0, 0) : target.set(skyLight, 0);

        return section.getLightData(x, y, z, target);
    }

    @Override
    public int getMinY(int x, int z) {
        return sectionMin * 16;
    }

    @Override
    public int getMaxY(int x, int z) {
        return sectionMax * 16 + 15;
    }

    @Override
    public boolean hasWorldSurfaceHeights() {
        return hasWorldSurfaceHeights;
    }

    @Override
    public int getWorldSurfaceY(int x, int z) {
        return worldSurfaceHeights.get(linearIndex16(x, z)) + worldMinY;
    }

    @Override
    public boolean hasOceanFloorHeights() {
        return hasOceanFloorHeights;
    }

    @Override
    public int getOceanFloorY(int x, int z) {
        return oceanFloorHeights.get(linearIndex16(x, z)) + worldMinY;
    }

    @Override
    public @Nullable BlockEntity getBlockEntity(int x, int y, int z) {
        return blockEntities.get(chunkIndex16(x, y, z));
    }

    @Override
    public void iterateBlockEntities(Consumer<BlockEntity> consumer) {
        blockEntities.values().forEach(consumer);
    }

    @Override
    public int getContentHash() {
        if (contentHash == 0) contentHash = contentHash(data);
        return contentHash;
    }

    /**
     * Hashes what the renderer can read: status, block-states, biomes, light, the ocean-floor heightmap (cave-detection)
     * and the parsed block-entities. Not inhabited-time, ticks, the other heightmaps or block-entity contents like
     * hopper and furnace items, which change on most chunk-saves without changing the map.
     */
    static int contentHash(Data data) {
        long h = mix(0, STATUS_EMPTY.equals(data.status) ? 0 : STATUS_FULL.equals(data.status) ? 2 : 1);
        h = mix(h, data.heightmaps.oceanFloor);
        if (data.sections != null) {
            for (SectionData section : data.sections) {
                h = mix(h, section.y);
                h = mix(h, section.blockStates.palette.length);
                for (BlockState state : section.blockStates.palette) h = mix(h, state.toString());
                h = mix(h, section.blockStates.data);
                h = mix(h, section.biomes.palette.length);
                for (Key biome : section.biomes.palette) h = mix(h, biome.getFormatted());
                h = mix(h, section.biomes.data);
                h = mix(h, section.blockLight);
                h = mix(h, section.skyLight);
            }
        }
        long blockEntities = 0; // summed, so their order in the file does not matter
        for (BlockEntity be : data.blockEntities)
            if (be != null) blockEntities += mix(mix(mix(mix(1, be.getX()), be.getY()), be.getZ()), be.toString());
        h = mix(h, blockEntities);
        int hash = (int) (h ^ h >>> 32);
        return hash != 0 ? hash : 1;
    }

    private static long mix(long h, long value) {
        return Long.rotateLeft(h ^ value * 0x9E3779B97F4A7C15L, 31) * 0xBF58476D1CE4E5B9L;
    }

    private static long mix(long h, long[] values) {
        h = mix(h, values.length);
        for (long value : values) h = mix(h, value);
        return h;
    }

    private static long mix(long h, byte[] values) {
        h = mix(h, values.length);
        ByteBuffer buffer = ByteBuffer.wrap(values);
        int i = 0;
        for (; i + 8 <= values.length; i += 8) h = mix(h, buffer.getLong(i));
        for (; i < values.length; i++) h = mix(h, values[i]);
        return h;
    }

    private static long mix(long h, String value) {
        h = mix(h, value.length());
        for (int i = 0; i < value.length(); i++) h = mix(h, value.charAt(i));
        return h;
    }

    private @Nullable Section getSection(int y) {
        y -= sectionMin;
        if (y < 0 || y >= this.sections.length) return null;
        return this.sections[y];
    }

    protected static class Section {

        private final int sectionY;
        private final BlockState[] blockPalette;
        private final Biome[] biomePalette;
        private final PackedIntArrayAccess blocks;
        private final PackedIntArrayAccess biomes;
        private final byte[] blockLight;
        private final byte[] skyLight;

        public Section(MCAWorld world, SectionData sectionData) {
            this.sectionY = sectionData.y;

            this.blockPalette = sectionData.blockStates.palette;

            this.biomePalette = new Biome[sectionData.biomes.palette.length];
            for (int i = 0; i < this.biomePalette.length; i++) {
                Biome biome = world.getDataPack().getBiome(sectionData.biomes.palette[i]);
                if (biome == null) biome = Biome.DEFAULT;
                this.biomePalette[i] = biome;
            }

            this.blocks = new PackedIntArrayAccess(sectionData.blockStates.data, BLOCKS_PER_SECTION);
            this.biomes = new PackedIntArrayAccess(Math.max(ceilLog2(this.biomePalette.length), 1), sectionData.biomes.data);

            this.blockLight = sectionData.blockLight;
            this.skyLight = sectionData.skyLight;
        }

        public BlockState getBlockState(int x, int y, int z) {
            if (blockPalette.length == 1) return blockPalette[0];
            if (blockPalette.length == 0) return BlockState.AIR;

            int id = blocks.get(linearIndex16(x, y, z));
            if (id >= blockPalette.length) {
                Logger.global.noFloodWarning("palette-warning", "Got block-palette id " + id + " but palette has size of " + blockPalette.length + ".");
                return BlockState.MISSING;
            }

            return blockPalette[id];
        }

        public Biome getBiome(int x, int y, int z) {
            if (biomePalette.length == 1) return biomePalette[0];
            if (biomePalette.length == 0) return Biome.DEFAULT;

            int id = biomes.get(linearIndex16(x, y, z));
            if (id >= biomePalette.length) {
                Logger.global.noFloodWarning("biome-palette-warning", "Got biome-palette id " + id + " but palette has size of " + biomePalette.length + ".");
                return Biome.DEFAULT;
            }

            return biomePalette[id];
        }

        public LightData getLightData(int x, int y, int z, LightData target) {
            if (blockLight.length == 0 && skyLight.length == 0) return target.set(0, 0);

            int blockByteIndex = linearIndex16(x, y, z);
            int blockHalfByteIndex = blockByteIndex >> 1; // blockByteIndex / 2
            boolean largeHalf = (blockByteIndex & 0x1) != 0; // (blockByteIndex % 2) == 0

            return target.set(
                    this.skyLight.length > blockHalfByteIndex ? MCAUtil.getByteHalf(this.skyLight[blockHalfByteIndex], largeHalf) : 0,
                    this.blockLight.length > blockHalfByteIndex ? MCAUtil.getByteHalf(this.blockLight[blockHalfByteIndex], largeHalf) : 0
            );
        }

        public int getSectionY() {
            return sectionY;
        }

    }

    @Getter
    @SuppressWarnings("FieldMayBeFinal")
    public static class Data extends MCAChunk.Data {

        private Key status = STATUS_EMPTY;

        @NBTName("InhabitedTime")
        private long inhabitedTime = 0;

        @NBTName("Heightmaps")
        private HeightmapsData heightmaps = new HeightmapsData();

        private SectionData @Nullable [] sections = null;

        @NBTDeserializer(LenientBlockEntityArrayDeserializer.class)
        private @Nullable BlockEntity [] blockEntities = EMPTY_BLOCK_ENTITIES_ARRAY;

    }

    @Getter
    @SuppressWarnings("FieldMayBeFinal")
    public static class HeightmapsData {

        @NBTName("WORLD_SURFACE")
        private long[] worldSurface = EMPTY_LONG_ARRAY;

        @NBTName("OCEAN_FLOOR")
        private long[] oceanFloor = EMPTY_LONG_ARRAY;

    }

    @Getter
    @SuppressWarnings("FieldMayBeFinal")
    public static class SectionData {

        @NBTName("Y")
        private int y = 0;

        @NBTName("BlockLight")
        private byte[] blockLight = EMPTY_BYTE_ARRAY;

        @NBTName("SkyLight")
        private byte[] skyLight = EMPTY_BYTE_ARRAY;

        private BlockStatesData blockStates = new BlockStatesData();

        private BiomesData biomes = new BiomesData();

    }

    @Getter
    @SuppressWarnings("FieldMayBeFinal")
    public static class BlockStatesData {

        private BlockState[] palette = EMPTY_BLOCKSTATE_ARRAY;

        private long[] data = EMPTY_LONG_ARRAY;

    }

    @Getter
    @SuppressWarnings("FieldMayBeFinal")
    public static class BiomesData {

        private Key[] palette = EMPTY_KEY_ARRAY;

        private long[] data = EMPTY_LONG_ARRAY;

    }

}
