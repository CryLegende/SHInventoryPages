package org.Cry_Legende.sHInventoryPages.inventory;

import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Objets mis de côté : un objet donné à un joueur qui ne trouve de place ni dans l'inventaire porté ni dans ses autres
 * pages attend ici, puis arrive tout seul dès qu'une place se libère (voir InventoryManager#deliverAside).
 *
 * <p>Une liste par joueur chargé ici, piles regroupées ({@code isSimilar}) jusqu'à leur taille, au plus
 * {@code maxStacks} piles. Les ajouts arrivent sur le fil du monde du joueur (objet apparu sur lui) ou sur le fil
 * principal ; la livraison et les écritures partent du fil principal. Chaque liste a son propre verrou.</p>
 *
 * <p>Chaque changement donne à la liste une nouvelle version, croissante pour tout le serveur (même d'un démarrage à
 * l'autre) ; chaque écriture part d'une copie complète, dans la file du joueur : la base reçoit toujours les versions
 * dans l'ordre et la dernière écrite est la plus récente. Une liste n'existe que pour un joueur dont la ligne a été lue
 * à son chargement : sans cette lecture, rien n'est mis de côté ni écrit, pour ne jamais remplacer en base une liste
 * qu'on n'a pas vue. Elle disparaît à son départ, une fois sa dernière version mise dans la file.</p>
 */
final class AsideItems {

    /** Taille au-delà de laquelle le codec des pages refuse une liste (ItemCodec). */
    static final int CODEC_LIMIT = 1000;

    /** Versions croissantes d'un démarrage à l'autre : microsecondes de l'horloge, jamais deux fois la même. */
    private static final AtomicLong VERSIONS = new AtomicLong();

    static long nextVersion() {
        long now = System.currentTimeMillis() * 1000L;
        return VERSIONS.updateAndGet(last -> Math.max(last + 1, now));
    }

    private static final class Entry {
        /** Piles en attente, dans l'ordre d'arrivée. Touchées sous le verrou de l'entrée. */
        final List<ItemStack> stacks = new ArrayList<>();
        /** Version de session du chargement (mode réseau), -1 sinon. */
        final long epoch;
        /** Version de la liste, changée à chaque ajout ou retrait. */
        long version;
        /** Dernière version mise dans la file d'écriture. */
        long queued;
        /** Dernière version confirmée en base. */
        long written;

        Entry(long epoch, long version) {
            this.epoch = epoch;
            this.version = version;
            this.queued = version;
            this.written = version;
        }
    }

    /** Copie d'une liste à écrire, avec sa version et la version de session qui l'a produite. */
    record Pending(UUID uuid, List<ItemStack> stacks, long version, long epoch) {
    }

    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();

    /**
     * Liste du joueur à son chargement. {@code dirty} : la liste ne vient pas de la base (copie de secours reprise) et
     * doit y être écrite.
     *
     * @return la version de la liste
     */
    long loaded(UUID uuid, List<ItemStack> stacks, long epoch, boolean dirty) {
        Entry entry = new Entry(epoch, nextVersion());
        if (dirty) {
            entry.queued = 0L;
            entry.written = 0L;
        }
        for (ItemStack stack : stacks) {
            if (stack != null && !stack.isEmpty()) entry.stacks.add(stack.clone());
        }
        entries.put(uuid, entry);
        return entry.version;
    }

    /** Vrai si la liste du joueur a été lue : on peut y mettre des objets. */
    boolean isOpen(UUID uuid) {
        return entries.containsKey(uuid);
    }

    /**
     * Met de côté au plus {@code amount} exemplaires de {@code template} : complète les piles semblables, puis ajoute des
     * piles tant que la liste a moins de {@code maxStacks} piles.
     *
     * @return le nombre d'exemplaires mis de côté (0 si la liste n'est pas lue ou est pleine)
     */
    int add(UUID uuid, ItemStack template, int amount, int maxStacks) {
        Entry entry = entries.get(uuid);
        if (entry == null || amount <= 0 || template == null || template.isEmpty()) return 0;
        int limit = Math.max(1, SlotFiller.stackLimit(template));
        int cap = Math.min(maxStacks, CODEC_LIMIT);
        int left = amount;
        synchronized (entry) {
            for (ItemStack stack : entry.stacks) {
                if (left <= 0) break;
                if (stack.getAmount() >= limit || !stack.isSimilar(template)) continue;
                int put = Math.min(left, limit - stack.getAmount());
                stack.setAmount(stack.getAmount() + put);
                left -= put;
            }
            while (left > 0 && entry.stacks.size() < cap) {
                int put = Math.min(left, limit);
                ItemStack stack = template.clone();
                stack.setAmount(put);
                entry.stacks.add(stack);
                left -= put;
            }
            if (left < amount) entry.version = nextVersion();
        }
        return amount - left;
    }

    /** Copie des {@code max} premières piles en attente, vide si aucune. */
    List<ItemStack> copy(UUID uuid, int max) {
        Entry entry = entries.get(uuid);
        if (entry == null) return List.of();
        synchronized (entry) {
            List<ItemStack> copy = new ArrayList<>(Math.min(max, entry.stacks.size()));
            for (ItemStack stack : entry.stacks) {
                if (copy.size() >= max) break;
                copy.add(stack.clone());
            }
            return copy;
        }
    }

    /** Copie d'au plus {@code max} piles semblables à l'une des {@code templates} (piles incomplètes du joueur). */
    List<ItemStack> copyMatching(UUID uuid, List<ItemStack> templates, int max) {
        Entry entry = entries.get(uuid);
        if (entry == null || templates.isEmpty()) return List.of();
        synchronized (entry) {
            List<ItemStack> copy = new ArrayList<>();
            for (ItemStack stack : entry.stacks) {
                if (copy.size() >= max) break;
                for (ItemStack template : templates) {
                    if (stack.isSimilar(template)) {
                        copy.add(stack.clone());
                        break;
                    }
                }
            }
            return copy;
        }
    }

    /**
     * Retire ce qui a été livré : {@code delivered[i]} exemplaires semblables à la pile {@code i} de la copie
     * {@code copied}. Les piles sont retrouvées par leur contenu, la liste ayant pu recevoir des objets entre la copie
     * et la livraison.
     */
    void consume(UUID uuid, List<ItemStack> copied, int[] delivered) {
        Entry entry = entries.get(uuid);
        if (entry == null) return;
        synchronized (entry) {
            boolean changed = false;
            for (int i = 0; i < copied.size(); i++) {
                int left = delivered[i];
                if (left <= 0) continue;
                ItemStack template = copied.get(i);
                for (ItemStack stack : entry.stacks) {
                    if (left <= 0) break;
                    if (stack.getAmount() <= 0 || !stack.isSimilar(template)) continue;
                    int taken = Math.min(left, stack.getAmount());
                    stack.setAmount(stack.getAmount() - taken);
                    left -= taken;
                    changed = true;
                }
            }
            if (changed) {
                entry.stacks.removeIf(stack -> stack.getAmount() <= 0);
                entry.version = nextVersion();
            }
        }
    }

    /** Nombre d'objets en attente, -1 si la liste du joueur n'est pas lue. */
    int count(UUID uuid) {
        Entry entry = entries.get(uuid);
        if (entry == null) return -1;
        synchronized (entry) {
            int total = 0;
            for (ItemStack stack : entry.stacks) total += stack.getAmount();
            return total;
        }
    }

    /** Joueurs qui ont des objets en attente (candidats à une livraison). */
    List<UUID> waiting() {
        List<UUID> out = new ArrayList<>();
        for (Map.Entry<UUID, Entry> e : entries.entrySet()) {
            Entry entry = e.getValue();
            synchronized (entry) {
                if (!entry.stacks.isEmpty()) out.add(e.getKey());
            }
        }
        return out;
    }

    /**
     * Listes changées depuis leur dernière mise en file ({@code only} : ces joueurs seulement, null : tous ; jamais ceux
     * de {@code skip}) : une copie de chacune, à écrire dans la file du joueur.
     */
    List<Pending> takeChanged(Set<UUID> only, Set<UUID> skip) {
        List<Pending> out = new ArrayList<>();
        for (Map.Entry<UUID, Entry> e : entries.entrySet()) {
            if (only != null && !only.contains(e.getKey())) continue;
            if (skip.contains(e.getKey())) continue;
            Pending pending = take(e.getKey(), e.getValue());
            if (pending != null) out.add(pending);
        }
        return out;
    }

    private static Pending take(UUID uuid, Entry entry) {
        synchronized (entry) {
            if (entry.version == entry.queued) return null;
            entry.queued = entry.version;
            List<ItemStack> copy = new ArrayList<>(entry.stacks.size());
            for (ItemStack stack : entry.stacks) copy.add(stack.clone());
            return new Pending(uuid, copy, entry.version, entry.epoch);
        }
    }

    /** Écriture réussie : sa version est confirmée en base. */
    void written(Pending pending) {
        Entry entry = entries.get(pending.uuid());
        if (entry == null) return;
        synchronized (entry) {
            if (pending.version() > entry.written) entry.written = pending.version();
        }
    }

    /** Écriture échouée : la liste sera remise dans la file au tour suivant (si le joueur est toujours là). */
    void failed(Pending pending) {
        Entry entry = entries.get(pending.uuid());
        if (entry == null) return;
        synchronized (entry) {
            if (entry.queued == pending.version()) entry.queued = 0L;
        }
    }

    /** Départ du joueur : la liste disparaît ; sa dernière version est rendue si elle n'est pas encore dans la file. */
    Pending remove(UUID uuid) {
        Entry entry = entries.remove(uuid);
        return entry == null ? null : take(uuid, entry);
    }

    /** Chargement échoué : la liste n'a jamais servi, elle est oubliée sans être écrite. */
    void discard(UUID uuid) {
        entries.remove(uuid);
    }

    /** Copies des listes dont la dernière version n'est pas confirmée en base (arrêt du plugin). */
    List<Pending> unconfirmed() {
        List<Pending> out = new ArrayList<>();
        for (Map.Entry<UUID, Entry> e : entries.entrySet()) {
            Entry entry = e.getValue();
            synchronized (entry) {
                if (entry.written >= entry.version) continue;
                List<ItemStack> copy = new ArrayList<>(entry.stacks.size());
                for (ItemStack stack : entry.stacks) copy.add(stack.clone());
                out.add(new Pending(e.getKey(), copy, entry.version, entry.epoch));
            }
        }
        return out;
    }
}
