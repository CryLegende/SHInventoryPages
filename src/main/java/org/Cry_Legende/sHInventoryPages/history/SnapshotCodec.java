package org.Cry_Legende.sHInventoryPages.history;

import org.Cry_Legende.sHInventoryPages.inventory.PlayerInventoryData;
import org.Cry_Legende.sHInventoryPages.util.ItemCodec;
import org.bukkit.inventory.ItemStack;

import java.io.IOException;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.logging.Logger;

/** Passage entre les objets du serveur et le bloc d'une sauvegarde ({@link SnapshotData}). */
public final class SnapshotCodec {

    private SnapshotCodec() {
    }

    /** Une sauvegarde relue : objets décodés. {@code armor}, {@code ender}, {@code extras} : null pour une ancienne copie sans eux. */
    public record Loaded(HistoryRecord record, Map<Integer, ItemStack[]> pages, ItemStack[] armor, ItemStack offHand,
                         ItemStack[] ender, SnapshotData.Extras extras) {

        /** Page portée au moment de la sauvegarde : l'inventaire porté (36 emplacements). */
        public ItemStack[] worn() {
            return pages.get(record.currentPage());
        }
    }

    /** Capture vers bloc (fil de l'historique). */
    public static SnapshotData encode(Capture capture, Logger log) throws IOException {
        SortedMap<Integer, byte[][]> pages = new TreeMap<>();
        for (Map.Entry<Integer, ItemStack[]> page : capture.pages().entrySet()) pages.put(page.getKey(), encodeSlots(page.getValue(), log));
        byte[][] armor = capture.armor() == null ? null : encodeSlots(capture.armor(), log);
        byte[] offHand = encodeSlot(capture.offHand(), log);
        byte[][] ender = capture.ender() == null ? null : encodeSlots(capture.ender(), log);
        return new SnapshotData(capture.currentPage(), capture.maxPages(), pages, armor, offHand, ender, capture.extras());
    }

    /** Ligne de base d'une sauvegarde ; l'identifiant est donné par la base. */
    public static HistoryRecord toRecord(Capture capture, SnapshotData data, int slots, int items) throws IOException {
        SnapshotData.Extras extras = data.extras();
        return new HistoryRecord(0L, capture.uuid(), capture.created(), capture.reason().key(), capture.currentPage(),
            capture.maxPages(), slots, items, data.contentHash(), "", HistoryRecord.FORMAT_BINARY,
            extras.hasLocation() ? extras.world() : null, extras.xpLevel(), data.toBytes());
    }

    /** Ligne de base vers objets (fil de l'historique). Une copie à l'ancien format n'a que ses pages. */
    public static Loaded decode(HistoryRecord record) throws IOException {
        if (record.format() != HistoryRecord.FORMAT_BINARY) return new Loaded(record, decodeLegacyPages(record.data()), null, null, null, null);
        SnapshotData data = SnapshotData.fromBytes(record.payload());
        Map<Integer, ItemStack[]> pages = new TreeMap<>();
        for (Map.Entry<Integer, byte[][]> page : data.pages().entrySet()) pages.put(page.getKey(), decodeSlots(page.getValue(), PlayerInventoryData.PAGE_SIZE));
        return new Loaded(record, pages, data.armor() == null ? null : decodeSlots(data.armor(), 4), ItemCodec.itemFromBytes(data.offHand()),
            data.ender() == null ? null : decodeSlots(data.ender(), 27), data.extras());
    }

    private static Map<Integer, ItemStack[]> decodeLegacyPages(String text) throws IOException {
        Map<Integer, ItemStack[]> pages = new TreeMap<>();
        if (text == null) return pages;
        for (String line : text.split("\n")) {
            int separator = line.indexOf('=');
            if (separator <= 0) continue;
            pages.put(Integer.parseInt(line.substring(0, separator)),
                ItemCodec.decodePage(line.substring(separator + 1), PlayerInventoryData.PAGE_SIZE));
        }
        return pages;
    }

    private static byte[][] encodeSlots(ItemStack[] items, Logger log) throws IOException {
        byte[][] slots = new byte[items.length][];
        for (int i = 0; i < items.length; i++) slots[i] = encodeSlot(items[i], log);
        return slots;
    }

    private static byte[] encodeSlot(ItemStack item, Logger log) throws IOException {
        if (item == null || item.isEmpty()) return null;
        byte[] bytes = ItemCodec.itemToBytes(item, log);
        if (bytes.length > SnapshotData.MAX_ITEM_BYTES) {
            log.warning("Objet trop gros pour une sauvegarde (" + bytes.length + " octets), laissé de côté : " + item.getAmount() + "x " + item.getType());
            return null;
        }
        return bytes;
    }

    private static ItemStack[] decodeSlots(byte[][] slots, int size) throws IOException {
        ItemStack[] items = new ItemStack[Math.max(size, slots.length)];
        for (int i = 0; i < slots.length; i++) items[i] = ItemCodec.itemFromBytes(slots[i]);
        return items;
    }
}
