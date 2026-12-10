package org.Cry_Legende.sHInventoryPages.history;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SnapshotDataTest {

    private static byte[] item(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static SnapshotData.Extras extras(int level, String world, double x) {
        return new SnapshotData.Extras(level, 0.25f, 18.5, 17, 3.5f, world, x, 64.0, -12.5, 90f, 10f);
    }

    private static SnapshotData sample(int level, String world, double x) {
        TreeMap<Integer, byte[][]> pages = new TreeMap<>();
        byte[][] worn = new byte[36][];
        worn[0] = item("diamant");
        worn[8] = item("pomme");
        worn[35] = item("x".repeat(5000));
        pages.put(1, worn);
        pages.put(3, new byte[36][]);
        byte[][] armor = new byte[4][];
        armor[3] = item("casque");
        byte[][] ender = new byte[27][];
        ender[26] = item("elytre");
        return new SnapshotData(1, 5, pages, armor, item("bouclier"), ender, extras(level, world, x));
    }

    @Test
    void roundTripKeepsEverything() throws IOException {
        SnapshotData original = sample(30, "world", 10.5);
        SnapshotData read = SnapshotData.fromBytes(original.toBytes());
        assertEquals(1, read.currentPage());
        assertEquals(5, read.maxPages());
        assertEquals(original.extras(), read.extras());
        assertEquals(original.pages().keySet(), read.pages().keySet());
        for (Map.Entry<Integer, byte[][]> page : original.pages().entrySet()) {
            assertTrue(Arrays.deepEquals(page.getValue(), read.pages().get(page.getKey())));
        }
        assertArrayEquals(original.armor()[3], read.armor()[3]);
        assertNull(read.armor()[0]);
        assertArrayEquals(original.offHand(), read.offHand());
        assertArrayEquals(original.ender()[26], read.ender()[26]);
        assertEquals(27, read.ender().length);
    }

    @Test
    void equipmentAndEnderChestAreOptional() throws IOException {
        TreeMap<Integer, byte[][]> pages = new TreeMap<>();
        pages.put(2, new byte[36][]);
        SnapshotData bare = new SnapshotData(2, 2, pages, null, null, null, extras(0, null, 0));
        SnapshotData read = SnapshotData.fromBytes(bare.toBytes());
        assertNull(read.armor());
        assertNull(read.offHand());
        assertNull(read.ender());
        assertTrue(!read.extras().hasLocation());
    }

    @Test
    void compressionShrinksRepetitiveItems() throws IOException {
        SnapshotData data = sample(1, "world", 0);
        assertTrue(data.toBytes().length < 1000, "bloc de " + data.toBytes().length + " octets");
    }

    @Test
    void hashIgnoresLocationButNotContent() {
        assertEquals(sample(30, "world", 10.5).contentHash(), sample(30, "world_nether", -300).contentHash());
        assertNotEquals(sample(30, "world", 1).contentHash(), sample(31, "world", 1).contentHash());
        SnapshotData changed = sample(30, "world", 1);
        changed.pages().get(1)[0] = item("netherite");
        assertNotEquals(sample(30, "world", 1).contentHash(), changed.contentHash());
    }

    @Test
    void invalidBlocksAreRefused() throws IOException {
        byte[] good = sample(1, "world", 0).toBytes();
        assertThrows(IOException.class, () -> SnapshotData.fromBytes(new byte[]{1, 2, 3}));
        assertThrows(IOException.class, () -> SnapshotData.fromBytes(Arrays.copyOf(good, good.length / 2)));
    }

    @Test
    void anOversizedItemIsLeftOutInsteadOfBreakingTheBackup() throws IOException {
        SnapshotData data = sample(1, "world", 0);
        data.pages().get(1)[1] = new byte[SnapshotData.MAX_ITEM_BYTES + 1];
        SnapshotData read = SnapshotData.fromBytes(data.toBytes());
        assertNull(read.pages().get(1)[1]);
        assertArrayEquals(item("diamant"), read.pages().get(1)[0]);
    }
}
