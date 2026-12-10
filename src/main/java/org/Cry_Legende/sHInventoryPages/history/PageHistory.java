package org.Cry_Legende.sHInventoryPages.history;

import org.Cry_Legende.sHInventoryPages.SHInventoryPages;
import org.Cry_Legende.sHInventoryPages.config.ConfigManager;
import org.Cry_Legende.sHInventoryPages.inventory.PlayerInventoryData;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/**
 * Sauvegardes des joueurs : tout ce qu'un joueur porte, gardé en un seul enregistrement compressé (inventaire porté,
 * armure, main secondaire, toutes les pages, coffre de l'End, expérience, santé, position). Elles sont prises à la
 * connexion, à la déconnexion, à chaque changement de monde, à la mort, toutes les {@code history.periodic_minutes}
 * minutes, sur demande du staff, avant toute opération qui touche à toutes les pages et avant toute restauration.
 *
 * <p>Les objets sont clonés sur le fil du joueur ; l'encodage, la compression et l'écriture se font sur un fil dédié,
 * dans l'ordre où les sauvegardes ont été prises. Aucune requête n'est jamais lancée depuis un fil de jeu.</p>
 */
public final class PageHistory {

    /** Cause d'une sauvegarde ; la clé sert dans la config (history.max_copies) et en base. */
    public enum Reason {
        JOIN(true),
        QUIT(true),
        WORLD(true),
        DEATH(false),
        PERIODIC(true),
        MANUAL(false),
        OPERATION(false),
        RESTORE(false);

        /** Sauvegarde identique à la précédente du joueur : pas gardée une seconde fois. */
        private final boolean skipDuplicate;

        Reason(boolean skipDuplicate) {
            this.skipDuplicate = skipDuplicate;
        }

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Reason of(String key) {
            for (Reason reason : values()) {
                if (reason.key().equalsIgnoreCase(key)) return reason;
            }
            return null;
        }
    }

    private final SHInventoryPages plugin;
    private final ConfigManager config;
    private final ExecutorService executor;
    /** Empreinte de la dernière sauvegarde de chaque joueur (lue en base à la première de la session). */
    private final Map<UUID, String> lastHash = new ConcurrentHashMap<>();
    private volatile boolean enabled;

    public PageHistory(SHInventoryPages plugin) {
        this.plugin = plugin;
        this.config = plugin.getConfigManager();
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "SHInventoryPages-History");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Crée la table si besoin ; l'historique reste coupé si elle est inutilisable ou si history.enabled vaut false. */
    public void start() {
        enabled = config.isHistoryEnabled() && plugin.getDatabaseManager().createHistoryTable();
    }

    /** /shinventorypages reload : history.enabled relu (la table existe déjà ou est créée à ce moment, sur le fil de l'historique). */
    public void reload() {
        if (!config.isHistoryEnabled()) {
            enabled = false;
            return;
        }
        // La table se crée en base : jamais sur le thread principal ; l'historique ne s'allume qu'une fois prête
        try {
            executor.execute(() -> enabled = plugin.getDatabaseManager().createHistoryTable());
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Plugin arrêté
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Sauvegarde du joueur (pages déjà clonées par l'appelant, page portée comprise), à appeler sur son fil ; écrite
     * plus tard sur le fil de l'historique. Sans effet si l'historique est coupé ou si cette cause ne garde rien.
     */
    public void record(Player player, PlayerInventoryData data, Map<Integer, ItemStack[]> pages, Reason reason) {
        if (!enabled) return;
        if (config.getHistoryMaxCopies(reason.key()) <= 0) return;
        Capture capture;
        try {
            capture = capture0(player, data, pages, reason);
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, "Lecture de " + player.getName() + " pour sa sauvegarde (" + reason.key() + ") échouée", e);
            return;
        }
        try {
            executor.execute(() -> write(capture, false));
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Plugin arrêté : plus d'écriture possible
        }
    }

    /** Ce que porte le joueur à cet instant (à lire sur son fil, objets clonés). */
    public Capture capture(Player player, PlayerInventoryData data, Map<Integer, ItemStack[]> pages, Reason reason) {
        return capture0(player, data, pages, reason);
    }

    /** Empreinte du contenu d'une capture, la même que celle de la sauvegarde écrite ; encode donc les objets (restauration seulement). */
    public String hashOf(Capture capture) throws java.io.IOException {
        return SnapshotCodec.encode(capture, plugin.getLogger()).contentHash();
    }

    /**
     * Écrit tout de suite une capture, quoi qu'il en soit du nombre réglé pour sa cause (au moins 1) et sans la comparer à
     * la précédente : sauvegarde « avant une restauration ». Le résultat est faux si l'écriture a échoué.
     */
    public CompletableFuture<Boolean> recordNow(Capture capture) {
        CompletableFuture<Boolean> done = new CompletableFuture<>();
        try {
            executor.execute(() -> done.complete(write(capture, true)));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            done.complete(false);
        }
        return done;
    }

    private static Capture capture0(Player player, PlayerInventoryData data, Map<Integer, ItemStack[]> pages, Reason reason) {
        PlayerInventory inv = player.getInventory();
        ItemStack[] armor = new ItemStack[4];
        ItemStack[] worn = inv.getArmorContents();
        for (int i = 0; i < armor.length && i < worn.length; i++) armor[i] = clone(worn[i]);
        ItemStack[] chest = player.getEnderChest().getContents();
        ItemStack[] ender = new ItemStack[chest.length];
        for (int i = 0; i < chest.length; i++) ender[i] = clone(chest[i]);
        Location at = player.getLocation();
        SnapshotData.Extras extras = new SnapshotData.Extras(player.getLevel(), player.getExp(), player.getHealth(),
            player.getFoodLevel(), player.getSaturation(), at.getWorld() == null ? null : at.getWorld().getName(),
            at.getX(), at.getY(), at.getZ(), at.getYaw(), at.getPitch());
        return new Capture(data.getUuid(), System.currentTimeMillis(), reason, data.getCurrentPage(), data.getMaxPages(),
            new HashMap<>(pages), armor, clone(inv.getItemInOffHand()), ender, extras);
    }

    private static ItemStack clone(ItemStack item) {
        return item == null || item.isEmpty() ? null : item.clone();
    }

    private boolean write(Capture capture, boolean forced) {
        UUID uuid = capture.uuid();
        Reason reason = capture.reason();
        try {
            int slots = 0;
            int items = 0;
            for (ItemStack[] page : capture.pages().values()) {
                for (ItemStack item : page) {
                    if (item == null || item.isEmpty()) continue;
                    slots++;
                    items += item.getAmount();
                }
            }
            for (ItemStack item : capture.ender()) {
                if (item == null || item.isEmpty()) continue;
                slots++;
                items += item.getAmount();
            }
            for (ItemStack item : capture.armor()) {
                if (item == null || item.isEmpty()) continue;
                slots++;
                items += item.getAmount();
            }
            if (capture.offHand() != null && !capture.offHand().isEmpty()) {
                slots++;
                items += capture.offHand().getAmount();
            }
            SnapshotData data = SnapshotCodec.encode(capture, plugin.getLogger());
            HistoryRecord record = SnapshotCodec.toRecord(capture, data, slots, items);
            if (reason.skipDuplicate && !forced) {
                // Un joueur sans rien sur lui n'a rien à retrouver ; une sauvegarde identique à la précédente non plus
                if (slots == 0 && capture.extras().xpLevel() == 0) return true;
                String last = lastHash.get(uuid);
                if (last == null) last = plugin.getDatabaseManager().lastHistoryHash(uuid);
                if (record.hash().equals(last)) {
                    lastHash.put(uuid, record.hash());
                    return true;
                }
            }
            plugin.getDatabaseManager().insertHistory(record);
            lastHash.put(uuid, record.hash());
            trim(uuid);
            return true;
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Sauvegarde de " + uuid + " (" + reason.key() + ") non écrite", e);
            return false;
        }
    }

    /** Ne garde que les sauvegardes permises par la config (nombre par cause, ancienneté) ; fil de l'historique. */
    private void trim(UUID uuid) throws Exception {
        long oldest = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(config.getHistoryRetentionDays());
        List<Long> expired = Retention.expired(plugin.getDatabaseManager().historyRows(uuid), reason -> reason.equals(Reason.RESTORE.key()) ? Math.max(1, config.getHistoryMaxCopies(reason)) : config.getHistoryMaxCopies(reason), oldest);
        plugin.getDatabaseManager().deleteHistory(expired);
    }

    /** Fin de session : l'empreinte connue n'est plus utile (relue en base à la prochaine connexion). */
    public void forget(UUID uuid) {
        try {
            executor.execute(() -> lastHash.remove(uuid));
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            lastHash.remove(uuid);
        }
    }

    /** Sauvegardes plus vieilles que history.retention_days supprimées (tâche horaire). */
    public void purgeOld() {
        if (!enabled) return;
        long before = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(config.getHistoryRetentionDays());
        try {
            executor.execute(() -> {
                try {
                    int removed = plugin.getDatabaseManager().purgeHistory(before);
                    if (removed > 0) plugin.getLogger().info(removed + " sauvegarde(s) supprimée(s) (trop anciennes)");
                } catch (Exception e) {
                    plugin.getLogger().log(Level.WARNING, "Nettoyage des sauvegardes échoué", e);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Plugin arrêté
        }
    }

    /** Sauvegardes d'un joueur (fil de l'historique). */
    public CompletableFuture<List<HistoryRecord>> list(UUID uuid, int offset, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return plugin.getDatabaseManager().listHistory(uuid, offset, limit);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, executor);
    }

    /** Sauvegarde complète, objets décodés (fil de l'historique) ; null si elle n'existe plus. */
    public CompletableFuture<SnapshotCodec.Loaded> load(long id) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                HistoryRecord record = plugin.getDatabaseManager().loadHistory(id);
                return record == null ? null : SnapshotCodec.decode(record);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, executor);
    }

    /** Arrêt du plugin : les sauvegardes en file (déconnexions de l'arrêt) sont écrites avant la fermeture de la base. */
    public void shutdown(long timeoutSeconds) {
        enabled = false;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(timeoutSeconds, TimeUnit.SECONDS)) {
                plugin.getLogger().warning("Sauvegardes encore en file à l'arrêt : abandonnées");
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
