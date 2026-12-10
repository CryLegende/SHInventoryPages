package org.Cry_Legende.sHInventoryPages.history;

import java.util.UUID;

/**
 * Sauvegarde d'un joueur à un moment donné, telle qu'elle est en base.
 *
 * @param id          identifiant (0 avant l'écriture)
 * @param created     date de la sauvegarde (ms)
 * @param reason      cause (clé de {@link PageHistory.Reason})
 * @param currentPage page portée à ce moment
 * @param slots       emplacements occupés, toutes pages comprises
 * @param items       objets, toutes pages comprises
 * @param hash        empreinte du contenu (SHA-256), pour ne pas garder deux fois la même sauvegarde
 * @param data        ancien format : pages encodées en texte, une par ligne « numéro=page » ; vide pour le format actuel
 * @param format      {@link #FORMAT_TEXT} (anciennes copies : pages seulement) ou {@link #FORMAT_BINARY}
 * @param world       monde de la position (null si inconnu)
 * @param xpLevel     niveau d'expérience
 * @param payload     format actuel : bloc compressé de {@link SnapshotData} ; null dans une liste
 */
public record HistoryRecord(long id, UUID uuid, long created, String reason, int currentPage, int maxPages,
                            int slots, int items, String hash, String data, int format, String world, int xpLevel,
                            byte[] payload) {

    public static final int FORMAT_TEXT = 1;
    public static final int FORMAT_BINARY = 2;
}
