package org.Cry_Legende.sHInventoryPages.history;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

/** Choix des sauvegardes d'un joueur à supprimer : au-delà du nombre gardé par cause, ou plus vieilles que la limite. */
public final class Retention {

    private Retention() {
    }

    /** Une sauvegarde telle que la liste la donne (sans son contenu). */
    public record Row(long id, String reason, long created) {
    }

    /**
     * Identifiants à supprimer. Pour chaque cause, seules les {@code keepFor(cause)} plus récentes (plus grands
     * identifiants) restent ; 0 ou moins supprime toute la cause. Toute sauvegarde créée avant {@code oldestAllowed} part aussi.
     */
    public static List<Long> expired(List<Row> rows, ToIntFunction<String> keepFor, long oldestAllowed) {
        Map<String, List<Row>> byReason = new HashMap<>();
        for (Row row : rows) byReason.computeIfAbsent(row.reason(), k -> new ArrayList<>()).add(row);
        List<Long> expired = new ArrayList<>();
        for (Map.Entry<String, List<Row>> entry : byReason.entrySet()) {
            int keep = keepFor.applyAsInt(entry.getKey());
            List<Row> newestFirst = new ArrayList<>(entry.getValue());
            newestFirst.sort(Comparator.comparingLong(Row::id).reversed());
            for (int i = 0; i < newestFirst.size(); i++) {
                Row row = newestFirst.get(i);
                if (i >= keep || row.created() < oldestAllowed) expired.add(row.id());
            }
        }
        return expired;
    }
}
