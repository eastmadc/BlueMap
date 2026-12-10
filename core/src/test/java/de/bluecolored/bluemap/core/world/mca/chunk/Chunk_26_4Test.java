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

import de.bluecolored.bluemap.core.world.mca.MCAUtil;
import de.bluecolored.bluenbt.NBTWriter;
import de.bluecolored.bluenbt.TagType;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

public class Chunk_26_4Test {

    @Test
    public void testContentHash() throws IOException {
        int base = hash(c -> {});
        assertEquals(base, hash(c -> {}));

        // changes the renderer does not read
        assertEquals(base, hash(c -> c.inhabitedTime = 1234), "inhabited time");
        assertEquals(base, hash(c -> c.hopperItems = 5), "hopper items");
        assertEquals(base, hash(c -> c.worldSurface = 7), "world-surface heightmap");

        // changes the renderer does read
        assertNotEquals(base, hash(c -> c.block = "minecraft:dirt"), "palette");
        assertNotEquals(base, hash(c -> c.blockData = 1), "block data");
        assertNotEquals(base, hash(c -> c.biome = "minecraft:desert"), "biome");
        assertNotEquals(base, hash(c -> c.skyLight = 14), "sky light");
        assertNotEquals(base, hash(c -> c.blockLight = 3), "block light");
        assertNotEquals(base, hash(c -> c.oceanFloor = 9), "ocean-floor heightmap");
        assertNotEquals(base, hash(c -> c.status = "minecraft:features"), "status");
        assertNotEquals(base, hash(c -> c.skullName = "Steve"), "skull name");
        assertNotEquals(base, hash(c -> c.skullX = 7), "skull position");
    }

    private static class Content {
        String status = "minecraft:full", block = "minecraft:stone", biome = "minecraft:plains", skullName = "";
        long inhabitedTime = 0, blockData = 0, worldSurface = 0, oceanFloor = 0;
        int hopperItems = 1, skyLight = 15, blockLight = 0, skullX = 4;
    }

    private static int hash(Consumer<Content> change) throws IOException {
        Content c = new Content();
        change.accept(c);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (NBTWriter w = new NBTWriter(out)) {
            w.beginCompound();
            w.name("DataVersion").value(5116);
            w.name("status").value(c.status);
            w.name("InhabitedTime").value(c.inhabitedTime);

            w.name("Heightmaps").beginCompound();
            w.name("WORLD_SURFACE").value(filled(37, c.worldSurface));
            w.name("OCEAN_FLOOR").value(filled(37, c.oceanFloor));
            w.endCompound();

            w.name("sections").beginList(1, TagType.COMPOUND);
            w.beginCompound();
            w.name("Y").value((byte) 0);
            w.name("block_states").beginCompound();
            w.name("palette").beginList(2, TagType.COMPOUND);
            w.beginCompound(); w.name("Name").value("minecraft:air"); w.endCompound();
            w.beginCompound(); w.name("Name").value(c.block); w.endCompound();
            w.endList();
            w.name("data").value(filled(256, c.blockData));
            w.endCompound();
            w.name("biomes").beginCompound();
            w.name("palette").beginList(1, TagType.STRING);
            w.value(c.biome);
            w.endList();
            w.endCompound();
            w.name("BlockLight").value(filled(c.blockLight));
            w.name("SkyLight").value(filled(c.skyLight));
            w.endCompound();
            w.endList();

            w.name("block_entities").beginList(2, TagType.COMPOUND);
            w.beginCompound();
            w.name("id").value("minecraft:hopper");
            w.name("x").value(1); w.name("y").value(2); w.name("z").value(3);
            w.name("TransferCooldown").value(c.hopperItems);
            w.name("Items").beginList(1, TagType.COMPOUND);
            w.beginCompound(); w.name("id").value("minecraft:dirt"); w.name("count").value(c.hopperItems); w.endCompound();
            w.endList();
            w.endCompound();
            w.beginCompound();
            w.name("id").value("minecraft:skull");
            w.name("x").value(c.skullX); w.name("y").value(5); w.name("z").value(6);
            w.name("custom_name").value(c.skullName);
            w.endCompound();
            w.endList();

            w.endCompound();
        }

        Chunk_26_4.Data data = MCAUtil.BLUENBT.read(new ByteArrayInputStream(out.toByteArray()), Chunk_26_4.Data.class);
        return Chunk_26_4.contentHash(data);
    }

    private static long[] filled(int length, long value) {
        long[] array = new long[length];
        Arrays.fill(array, value);
        return array;
    }

    private static byte[] filled(int nibble) {
        byte[] array = new byte[2048];
        Arrays.fill(array, (byte) (nibble << 4 | nibble));
        return array;
    }

}
