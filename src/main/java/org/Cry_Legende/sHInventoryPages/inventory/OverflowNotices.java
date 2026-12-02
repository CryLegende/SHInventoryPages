package org.Cry_Legende.sHInventoryPages.inventory;

import org.Cry_Legende.sHInventoryPages.config.ConfigManager;
import org.Cry_Legende.sHInventoryPages.util.MessageUtil;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Messages du débordement : objets rangés dans une autre page parce que l'inventaire porté est plein, mis de côté
 * (dons) ou laissés au sol parce que toutes les pages le sont.
 *
 * <p>Une ligne dans le chat quand le débordement commence, puis la barre d'action tient le compte tant qu'il dure :
 * miner avec un inventaire plein n'écrit plus une ligne toutes les trois secondes. Le débordement est fini après
 * {@code quietTicks} sans objet rangé ni laissé au sol ; le suivant recommence par une ligne dans le chat. Les pages
 * qui deviennent toutes pleines ont leur propre ligne, une fois par débordement, comme les premiers objets mis de côté.</p>
 *
 * <p>Les objets arrivent sur le fil du monde du joueur (ticks des mondes en parallèle) ou sur le fil principal (API) :
 * l'état d'un joueur est protégé par son propre verrou. La barre d'action part de {@link #flush()}, une tâche du fil
 * principal : au plus une par période et par joueur, toujours avec le dernier compte, même quand des dizaines
 * d'objets sont rangés dans le même tick (enchantement qui casse une zone).</p>
 */
final class OverflowNotices {

    private static final int NEVER = Integer.MIN_VALUE;

    private static final class State {
        /** Tick du dernier objet rangé ou laissé au sol. */
        int lastEvent = NEVER;
        /** Objets rangés dans les autres pages depuis le début du débordement. */
        int stored;
        /** Première page touchée par le dernier rangement. */
        int page;
        /** Dernière nouvelle : des objets sont restés au sol, toutes les pages pleines. */
        boolean full;
        /** Ligne « pages pleines » déjà écrite pendant ce débordement. */
        boolean fullAnnounced;
        /** Objets mis de côté depuis le début du débordement. */
        int aside;
        /** Ligne « mis de côté » déjà écrite pendant ce débordement. */
        boolean asideAnnounced;
    }

    private final ConfigManager config;
    private final Map<UUID, State> states = new ConcurrentHashMap<>();
    private final Set<UUID> pendingBars = ConcurrentHashMap.newKeySet();
    private volatile int quietTicks;
    private volatile boolean actionBar;

    OverflowNotices(ConfigManager config) {
        this.config = config;
    }

    void configure(int quietTicks, boolean actionBar) {
        this.quietTicks = quietTicks;
        this.actionBar = actionBar;
        if (!actionBar) pendingBars.clear();
    }

    private State state(UUID uuid) {
        return states.computeIfAbsent(uuid, k -> new State());
    }

    /** Début d'un débordement : aucun objet rangé ni laissé au sol depuis {@code quietTicks}. */
    private boolean startsAgain(State s, int now) {
        return s.lastEvent == NEVER || now - s.lastEvent > quietTicks;
    }

    /** {@code amount} objets rangés dans les autres pages, à partir de la page {@code page}. */
    void stored(Player player, int amount, int page) {
        if (amount <= 0) return;
        UUID uuid = player.getUniqueId();
        int now = Bukkit.getCurrentTick();
        boolean chat;
        State s = state(uuid);
        synchronized (s) {
            chat = startsAgain(s, now);
            if (chat) restart(s);
            s.lastEvent = now;
            s.stored += amount;
            s.page = page;
            s.full = false;
        }
        if (chat) {
            MessageUtil.sendMessage(player, config.getMessage("item_sent_to_next_page",
                "%amount%", String.valueOf(amount), "%page%", String.valueOf(page)));
        }
        if (actionBar) pendingBars.add(uuid);
    }

    /** Des objets sont restés au sol : l'inventaire porté et toutes les pages sont pleins. */
    void full(Player player) {
        UUID uuid = player.getUniqueId();
        int now = Bukkit.getCurrentTick();
        boolean chat;
        State s = state(uuid);
        synchronized (s) {
            if (startsAgain(s, now)) restart(s);
            s.lastEvent = now;
            s.full = true;
            chat = !s.fullAnnounced;
            s.fullAnnounced = true;
        }
        if (chat) MessageUtil.sendMessage(player, config.getMessage("all_pages_full"));
        if (actionBar) pendingBars.add(uuid);
    }

    /** Objets donnés mis de côté : ni l'inventaire porté ni les pages n'avaient de place. */
    void setAside(Player player, int amount) {
        if (amount <= 0) return;
        UUID uuid = player.getUniqueId();
        int now = Bukkit.getCurrentTick();
        boolean chat;
        State s = state(uuid);
        synchronized (s) {
            if (startsAgain(s, now)) restart(s);
            s.lastEvent = now;
            s.aside += amount;
            s.full = false;
            chat = !s.asideAnnounced;
            s.asideAnnounced = true;
        }
        if (chat) MessageUtil.sendMessage(player, config.getMessage("items_set_aside", "%amount%", String.valueOf(amount)));
        if (actionBar) pendingBars.add(uuid);
    }

    /** Objets mis de côté livrés : le prochain objet mis de côté a de nouveau sa ligne dans le chat. */
    void asideDelivered(UUID uuid) {
        State s = states.get(uuid);
        if (s == null) return;
        synchronized (s) {
            s.aside = 0;
            s.asideAnnounced = false;
        }
        pendingBars.remove(uuid);
    }

    /** Début d'un nouveau débordement : comptes remis à zéro, lignes du chat de nouveau permises. */
    private static void restart(State s) {
        s.stored = 0;
        s.aside = 0;
        s.fullAnnounced = false;
        s.asideAnnounced = false;
    }

    /** Barres d'action en attente : fil principal, tâche périodique. */
    void flush() {
        if (pendingBars.isEmpty()) return;
        Iterator<UUID> it = pendingBars.iterator();
        while (it.hasNext()) {
            UUID uuid = it.next();
            it.remove();
            Player player = Bukkit.getPlayer(uuid);
            State s = states.get(uuid);
            if (player == null || s == null) continue;
            String text;
            synchronized (s) {
                text = s.full
                    ? config.getMessage("all_pages_full_action_bar")
                    : s.aside > 0
                    ? config.getMessage("set_aside_action_bar", "%amount%", String.valueOf(s.aside))
                    : config.getMessage("overflow_action_bar",
                        "%amount%", String.valueOf(s.stored), "%page%", String.valueOf(s.page));
            }
            if (text == null || text.isBlank()) continue;
            player.sendActionBar(MessageUtil.component(text));
        }
    }

    void forget(UUID uuid) {
        states.remove(uuid);
        pendingBars.remove(uuid);
    }

    void clear() {
        states.clear();
        pendingBars.clear();
    }
}
