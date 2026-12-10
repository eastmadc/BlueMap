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
package de.bluecolored.bluemap.core.map.hires;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

public class PRBMWriterTest {

    // bytes per vertex of position, normal, color, uv, ao, blocklight, sunlight
    private static final int[] WIDTH = { 12, 3, 3, 8, 1, 1, 1 };

    @Test
    public void testVersion2() throws IOException {
        // write a bigger tile first, so the reused per-thread buffers hold longer, different data
        ArrayTileModel big = new ArrayTileModel(8);
        big.add(8);
        for (int f = 0; f < 8; f++) triangle(big, f, f % 3, f,0,0, f,1,0, f,1,1);
        write(big, true);

        ArrayTileModel model = new ArrayTileModel(4);
        model.add(4);
        // a quad as two triangles (a,b,c),(a,c,d)
        triangle(model, 0, 1, 0,0,0, 1,0,0, 1,0,1);
        triangle(model, 1, 1, 0,0,0, 1,0,1, 0,0,1);
        // the same quad again, but the second half has another material, so it can not be paired
        triangle(model, 2, 1, 0,1,0, 1,1,0, 1,1,1);
        triangle(model, 3, 2, 0,1,0, 1,1,1, 0,1,1);

        byte[] v1 = write(model, false), v2 = write(model, true);
        ByteBuffer in = ByteBuffer.wrap(v2).order(ByteOrder.LITTLE_ENDIAN);

        assertEquals(2, in.get());
        assertEquals(v1[1], in.get());
        int vertices = (in.get() & 0xFF) | (in.get() & 0xFF) << 8 | (in.get() & 0xFF) << 16;
        assertEquals(12, vertices);
        assertEquals(0, in.getShort() | in.get());

        // version 1 vertex rows that make up the 12 version 2 vertices
        int[] rows = { 0, 1, 2, 5, 6, 7, 8, 8, 9, 10, 11, 11 };
        int v1Pos = 8;
        for (int a = 0; a < WIDTH.length; a++) {
            int width = WIDTH[a];
            v1Pos = skipHeader(v1, v1Pos);
            in.position(skipHeader(v2, in.position()));

            if (a == 0) {
                // integer grid steps x, y, z, 0 (unsigned 16-bit) above the lowest whole block
                assertEquals(0x38, v2[8 + "position".length() + 1]);
                int[] origin = { in.getInt(), in.getInt(), in.getInt() };
                float[] step = { in.getFloat(), in.getFloat(), in.getFloat() };
                assertArrayEquals(new int[] { 0, 0, 0 }, origin);
                assertArrayEquals(new float[] { 1 / 1024f, 1 / 512f, 1 / 1024f }, step);
                ByteBuffer grid = ByteBuffer.wrap(lanes(in, 8, vertices)).order(ByteOrder.LITTLE_ENDIAN);
                ByteBuffer original = ByteBuffer.wrap(v1).order(ByteOrder.LITTLE_ENDIAN);
                for (int v = 0; v < vertices; v++) {
                    for (int c = 0; c < 3; c++) {
                        float position = original.getFloat(v1Pos + (rows[v] * 3 + c) * 4);
                        assertEquals(position, origin[c] + (grid.getShort(v * 8 + c * 2) & 0xFFFF) * step[c]);
                    }
                    assertEquals(0, grid.getShort(v * 8 + 6));
                }
            } else {
                byte[] bytes = lanes(in, width, vertices);
                for (int v = 0; v < vertices; v++) {
                    for (int b = 0; b < width; b++) {
                        assertEquals(v1[v1Pos + rows[v] * width + b], bytes[v * width + b], "vertex " + v + " byte " + b);
                    }
                }
            }
            v1Pos += width * 12;
        }

        // groups count indices: 2 quads of material 1, 1 quad of material 2
        in.position((in.position() + 3) & ~3);
        assertArrayEquals(new int[] { 1, 0, 12, 2, 12, 6, -1 }, new int[] {
                in.getInt(), in.getInt(), in.getInt(), in.getInt(), in.getInt(), in.getInt(), in.getInt()
        });
        assertFalse(in.hasRemaining());
    }

    @Test
    public void testVersion2GridPositions() throws IOException {
        // off the grid, below y = 0 and on both sides of a tile edge: rounded to the same grid in every tile
        float[] positions = {
                -0.3f, -64.0004f, 31.99951f,
                32.0004f, -63.001f, 0.000488f,
                5.00049f, 20.5f, -0.9999f
        };
        assertArrayEquals(round(positions), positions(write(model(positions), true)));

        // 200 blocks high does not fit 16 bits: rounded float positions
        positions[4] = 136.3f;
        byte[] v2 = write(model(positions), true);
        assertEquals(0x21, v2[8 + "position".length() + 1]);
        assertArrayEquals(round(positions), positions(v2));
    }

    @Test
    public void testEmptyModel() throws IOException {
        byte[] v1 = write(new ArrayTileModel(0), false), v2 = write(new ArrayTileModel(0), true);
        assertEquals(v1.length, v2.length);
        assertEquals(2, v2[0]);
        assertArrayEquals(Arrays.copyOfRange(v1, 1, v1.length), Arrays.copyOfRange(v2, 1, v2.length));
    }

    private static ArrayTileModel model(float... p) {
        ArrayTileModel model = new ArrayTileModel(1);
        model.add(1);
        triangle(model, 0, 0, p);
        return model;
    }

    private static float[] round(float[] p) {
        float[] rounded = new float[p.length];
        double[] grid = { 1024, 512, 1024 };
        for (int i = 0; i < p.length; i++) rounded[i] = (float) (Math.rint(p[i] * grid[i % 3]) / grid[i % 3]);
        return rounded;
    }

    // the first 3 positions of a version 2 file, decoded to floats
    private static float[] positions(byte[] v2) {
        ByteBuffer in = ByteBuffer.wrap(v2).order(ByteOrder.LITTLE_ENDIAN);
        int flags = v2[8 + "position".length() + 1];
        in.position(skipHeader(v2, 8));
        float[] p = new float[9];
        if (flags == 0x21) {
            byte[] bytes = lanes(in, 12, 4);
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(p);
            return p;
        }
        int[] origin = { in.getInt(), in.getInt(), in.getInt() };
        float[] step = { in.getFloat(), in.getFloat(), in.getFloat() };
        ByteBuffer grid = ByteBuffer.wrap(lanes(in, 8, 4)).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 9; i++)
            p[i] = (float) (origin[i % 3] + (grid.getShort(i / 3 * 8 + i % 3 * 2) & 0xFFFF) * (double) step[i % 3]);
        return p;
    }

    // undoes the byte lanes and their differences: the bytes of each vertex, vertex after vertex
    private static byte[] lanes(ByteBuffer in, int width, int vertices) {
        byte[] lanes = new byte[width * vertices], bytes = new byte[width * vertices];
        in.get(lanes);
        for (int lane = 0; lane < width; lane++) {
            byte value = 0;
            for (int v = 0; v < vertices; v++) {
                value += lanes[lane * vertices + v];
                bytes[v * width + lane] = value;
            }
        }
        return bytes;
    }

    private static void triangle(ArrayTileModel model, int face, int material, float... p) {
        model.setPositions(face, p[0], p[1], p[2], p[3], p[4], p[5], p[6], p[7], p[8]);
        model.setUvs(face, p[0], p[2], p[3], p[5], p[6], p[8]);
        model.setAOs(face, 1, 1, 1);
        model.setColor(face, 1, 1, 1);
        model.setSunlight(face, 15);
        model.setBlocklight(face, 0);
        model.setMaterialIndex(face, material);
    }

    private static byte[] write(ArrayTileModel model, boolean quads) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (PRBMWriter writer = new PRBMWriter(out, quads)) {
            writer.write(model);
        }
        return out.toByteArray();
    }

    private static int skipHeader(byte[] file, int pos) {
        while (file[pos++] != 0); // name
        return (pos + 1 + 3) & ~3; // flags and padding
    }

}
