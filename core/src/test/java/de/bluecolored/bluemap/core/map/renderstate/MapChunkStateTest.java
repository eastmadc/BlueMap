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
package de.bluecolored.bluemap.core.map.renderstate;

import de.bluecolored.bluemap.core.storage.OutputStreamAction;
import de.bluecolored.bluemap.core.storage.compression.Compression;
import de.bluecolored.bluemap.core.storage.file.FileGridStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.lang.reflect.Field;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class MapChunkStateTest {

    @TempDir Path dir;
    private boolean failFirstCell = true;

    @Test
    public void testFailedSaveRetriesWithoutSkippingOtherCells() throws IOException {
        FileGridStorage storage = storage();
        MapChunkState state = new MapChunkState(storage);
        state.set(0, 0, 1, 11);
        state.set(128, 0, 2, 22);

        assertFalse(state.trySave());
        assertFalse(storage.exists(0, 0));
        assertTrue(storage.exists(1, 0), "a failed cell must not skip later saves");

        failFirstCell = false;
        assertTrue(state.trySave(), "the failed cell remains modified for retry");
        state.reset();
        assertEquals(11, state.getContentHash(0, 0));
        assertEquals(22, state.getContentHash(128, 0));
    }

    @Test
    public void testFailedEvictionRetainsDirtyCell() throws Exception {
        FileGridStorage storage = storage();
        MapChunkState state = new MapChunkState(storage);
        for (int i = 0; i < 6; i++) state.set(i * 128, 0, i + 1, i + 11);

        assertFalse(state.trySave(), "eviction must not discard a failed write before the save barrier");
        assertFalse(storage.exists(0, 0));
        for (int i = 1; i < 6; i++) assertTrue(storage.exists(i, 0));
        assertEquals(4, retainedCellCount(state), "clean excess cells need not stay retained during a failure");

        failFirstCell = false;
        assertTrue(state.trySave());
        assertEquals(4, retainedCellCount(state));
        state.reset();
        for (int i = 0; i < 6; i++) assertEquals(i + 11, state.getContentHash(i * 128, 0));
    }

    private static int retainedCellCount(MapChunkState state) throws ReflectiveOperationException {
        Field field = CellStorage.class.getDeclaredField("cells");
        field.setAccessible(true);
        return ((Map<?, ?>) field.get(state)).size();
    }

    private FileGridStorage storage() {
        return new FileGridStorage(dir, ".dat", Compression.NONE, false) {
            @Override
            public <T extends Throwable> void write(int x, int z, OutputStreamAction<T> action) throws T, IOException {
                if (x == 0 && failFirstCell) throw new IOException("Injected first-cell write failure");
                super.write(x, z, action);
            }
        };
    }
}
