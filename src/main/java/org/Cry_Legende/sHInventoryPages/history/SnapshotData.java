package org.Cry_Legende.sHInventoryPages.history;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Contenu d'une sauvegarde, sans aucune classe du serveur : chaque objet est déjà encodé en octets (un tableau vide ou
 * null = emplacement vide). Tout tient dans un seul bloc compressé (GZIP) : pages, armure, main secondaire, coffre de
 * l'End, expérience, santé et position. Le passage objet vers octets se fait dans {@link SnapshotCodec}.
 *
 * @param pages  pages numérotées (la page portée en fait partie), 36 emplacements chacune
 * @param armor  4 emplacements (bottes, jambières, plastron, casque) ou null si la sauvegarde n'en a pas
 * @param offHand main secondaire (null = vide)
 * @param ender  coffre de l'End (27 emplacements) ou null si la sauvegarde n'en a pas
 */
public record SnapshotData(int currentPage, int maxPages, SortedMap<Integer, byte[][]> pages, byte[][] armor,
                           byte[] offHand, byte[][] ender, Extras extras) {

    /** Version du format écrit dans le bloc. */
    public static final int VERSION = 1;
    private static final int MAGIC = 0x53485342; // « SHSB »
    private static final int MAX_SLOTS = 1000;
    private static final int MAX_PAGES = 1000;
    /** Taille maximale d'un objet encodé : au-delà, la lecture le refuserait. */
    public static final int MAX_ITEM_BYTES = 1 << 22;

    /**
     * Ce qui n'est pas un objet.
     *
     * @param world monde de la position (null si inconnu)
     */
    public record Extras(int xpLevel, float xpProgress, double health, int food, float saturation, String world,
                         double x, double y, double z, float yaw, float pitch) {

        public boolean hasLocation() {
            return world != null && !world.isEmpty();
        }
    }

    /** Bloc compressé prêt à être écrit en base. */
    public byte[] toBytes() throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(2048);
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(buffer))) {
            out.writeInt(MAGIC);
            out.writeByte(VERSION);
            out.writeInt(extras.xpLevel());
            out.writeFloat(extras.xpProgress());
            out.writeDouble(extras.health());
            out.writeInt(extras.food());
            out.writeFloat(extras.saturation());
            out.writeUTF(extras.world() == null ? "" : extras.world());
            out.writeDouble(extras.x());
            out.writeDouble(extras.y());
            out.writeDouble(extras.z());
            out.writeFloat(extras.yaw());
            out.writeFloat(extras.pitch());
            writeContent(out);
        }
        return buffer.toByteArray();
    }

    /** Relit un bloc écrit par {@link #toBytes()} ; toute donnée invalide lève une exception. */
    public static SnapshotData fromBytes(byte[] raw) throws IOException {
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(raw)))) {
            if (in.readInt() != MAGIC) throw new IOException("Bloc de sauvegarde inconnu");
            int version = in.readUnsignedByte();
            if (version != VERSION) throw new IOException("Version de sauvegarde inconnue : " + version);
            int xpLevel = in.readInt();
            float xpProgress = in.readFloat();
            double health = in.readDouble();
            int food = in.readInt();
            float saturation = in.readFloat();
            String world = in.readUTF();
            Extras extras = new Extras(xpLevel, xpProgress, health, food, saturation, world.isEmpty() ? null : world,
                in.readDouble(), in.readDouble(), in.readDouble(), in.readFloat(), in.readFloat());
            int currentPage = in.readInt();
            int maxPages = in.readInt();
            int pageCount = in.readInt();
            if (pageCount < 0 || pageCount > MAX_PAGES) throw new IOException("Nombre de pages invalide : " + pageCount);
            SortedMap<Integer, byte[][]> pages = new TreeMap<>();
            for (int i = 0; i < pageCount; i++) {
                int number = in.readInt();
                pages.put(number, readSlots(in));
            }
            byte[][] armor = in.readBoolean() ? readSlots(in) : null;
            byte[] offHand = readSlot(in);
            byte[][] ender = in.readBoolean() ? readSlots(in) : null;
            return new SnapshotData(currentPage, maxPages, pages, armor, offHand, ender, extras);
        }
    }

    /** Empreinte du contenu (objets et niveau d'expérience, ni la date ni la position) : deux copies identiques ont la même. */
    public String contentHash() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (DataOutputStream out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
                writeContent(out);
                out.writeInt(extras.xpLevel());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException | IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private void writeContent(DataOutputStream out) throws IOException {
        out.writeInt(currentPage);
        out.writeInt(maxPages);
        out.writeInt(pages.size());
        for (Map.Entry<Integer, byte[][]> page : pages.entrySet()) {
            out.writeInt(page.getKey());
            writeSlots(out, page.getValue());
        }
        out.writeBoolean(armor != null);
        if (armor != null) writeSlots(out, armor);
        writeSlot(out, offHand);
        out.writeBoolean(ender != null);
        if (ender != null) writeSlots(out, ender);
    }

    private static void writeSlots(DataOutputStream out, byte[][] slots) throws IOException {
        out.writeInt(slots.length);
        for (byte[] slot : slots) writeSlot(out, slot);
    }

    private static void writeSlot(DataOutputStream out, byte[] slot) throws IOException {
        // Un objet que la lecture refuserait rendrait toute la sauvegarde illisible : il est laissé de côté (le codec le journalise)
        if (slot == null || slot.length == 0 || slot.length > MAX_ITEM_BYTES) {
            out.writeInt(0);
            return;
        }
        out.writeInt(slot.length);
        out.write(slot);
    }

    private static byte[][] readSlots(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > MAX_SLOTS) throw new IOException("Nombre d'emplacements invalide : " + size);
        byte[][] slots = new byte[size][];
        for (int i = 0; i < size; i++) slots[i] = readSlot(in);
        return slots;
    }

    private static byte[] readSlot(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length == 0) return null;
        if (length < 0 || length > MAX_ITEM_BYTES) throw new IOException("Longueur d'objet invalide : " + length);
        byte[] data = in.readNBytes(length);
        if (data.length != length) throw new EOFException("Sauvegarde tronquée");
        return data;
    }
}
