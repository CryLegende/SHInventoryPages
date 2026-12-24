package org.Cry_Legende.sHInventoryPages.history;

import org.Cry_Legende.sHInventoryPages.SHInventoryPages;
import org.Cry_Legende.sHInventoryPages.config.ConfigManager;
import org.Cry_Legende.sHInventoryPages.inventory.InventoryManager;
import org.Cry_Legende.sHInventoryPages.inventory.PlayerInventoryData;
import org.Cry_Legende.sHInventoryPages.util.MessageUtil;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.jetbrains.annotations.NotNull;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Menus des sauvegardes d'un joueur ({@code /sauvegardes <joueur>}), dans la charte des menus SkyHand : la liste des
 * sauvegardes (la plus récente d'abord), puis une sauvegarde (inventaire porté, armure, main secondaire, boutons pour
 * les pages, le coffre de l'End, l'expérience et la position). Un clic sur un objet en donne une copie au staff ;
 * rendre l'inventaire porté, une page, le coffre de l'End ou l'expérience demande une confirmation avec justification
 * ({@link RestoreDialog}) et n'est possible que pour un joueur connecté.
 */
public final class HistoryMenus implements Listener {

    private static final String VIEW = "shinventorypages.history";
    private static final String RESTORE = "shinventorypages.history.restore";
    private static final String RESTORE_SELF = "shinventorypages.history.restore.self";
    /** Sauvegardes (ou pages) par page de liste : les sept cases du milieu des quatre lignes du milieu. */
    private static final int PER_PAGE = 28;
    private static final int[] CELLS = new int[PER_PAGE];
    private static final int SLOT_PREVIOUS = 48;
    private static final int SLOT_BACK = 49;
    private static final int SLOT_NEXT = 50;
    private static final ItemFlag[] HIDDEN = {ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ADDITIONAL_TOOLTIP, ItemFlag.HIDE_ENCHANTS,
        ItemFlag.HIDE_UNBREAKABLE};

    static {
        for (int i = 0; i < PER_PAGE; i++) CELLS[i] = 10 + (i / 7) * 9 + i % 7;
    }

    private final SHInventoryPages plugin;
    private final ConfigManager config;
    private final RestoreDialog dialog;
    private final ActionLog log;

    public HistoryMenus(SHInventoryPages plugin) {
        this.plugin = plugin;
        this.config = plugin.getConfigManager();
        this.dialog = new RestoreDialog(plugin);
        this.log = new ActionLog(plugin);
    }

    /** Le joueur dont on regarde les sauvegardes. */
    private record Target(UUID uuid, String name) {
    }

    /** Ce qu'une restauration remplace. */
    private enum Kind {WORN, PAGE, ENDER, XP}

    @FunctionalInterface
    private interface Action {
        void click(Player staff);
    }

    /** Un menu ouvert : chaque case porte une action, rien n'y est déplaçable. */
    private abstract class Menu implements InventoryHolder {
        final Target target;
        private final Action[] actions = new Action[54];
        private final String[] sounds = new String[54];
        Inventory inventory;
        /** Le membre du staff à qui le menu est montré (renseigné avant {@link #build}). */
        Player viewer;

        Menu(Target target) {
            this.target = target;
        }

        abstract String title();

        abstract void build();

        /** Remplit puis ouvre le menu ; sur le thread du staff. */
        final void show(Player staff) {
            viewer = staff;
            inventory = Bukkit.createInventory(this, 54, MessageUtil.component(MessageUtil.colorize(title())));
            java.util.Arrays.fill(actions, null);
            build();
            frame();
            staff.openInventory(inventory);
        }

        /** Un clic ordinaire (son « clic »). */
        final void place(int slot, ItemStack item, Action action) {
            put(slot, item, action, "toggle_on");
        }

        /** Un clic qui ouvre un autre menu (son « navigation »). */
        final void nav(int slot, ItemStack item, Action action) {
            put(slot, item, action, "navigate");
        }

        private void put(int slot, ItemStack item, Action action, String sound) {
            inventory.setItem(slot, item);
            actions[slot] = action;
            sounds[slot] = sound;
        }

        /** Bouton du bas : « Retour » si le menu a un retour, sinon « Fermer ». */
        final void exit(Runnable back) {
            if (back == null) {
                nav(SLOT_BACK, plain(Material.BARRIER, config.getRawMessage("sv_close"), List.of()), Player::closeInventory);
            } else {
                nav(SLOT_BACK, plain(config.getMenuMaterial("back", Material.PAPER), config.getRawMessage("sv_back"), List.of()), staff -> back.run());
            }
        }

        /** La charte : vitre grise de part et d'autre du centre, vitre noire sur toutes les autres cases libres. */
        private void frame() {
            ItemStack gray = plain(config.getMenuMaterial("filler", Material.GRAY_STAINED_GLASS_PANE), " ", List.of());
            for (int slot : new int[]{3, 5, 48, 50}) {
                if (empty(inventory.getItem(slot))) inventory.setItem(slot, gray);
            }
            ItemStack black = plain(config.getMenuMaterial("frame", Material.BLACK_STAINED_GLASS_PANE), " ", List.of());
            for (int slot = 0; slot < 54; slot++) {
                if (empty(inventory.getItem(slot))) inventory.setItem(slot, black);
            }
        }

        final void click(Player staff, int slot) {
            if (slot < 0 || slot >= actions.length || actions[slot] == null) return;
            sound(staff, sounds[slot]);
            actions[slot].click(staff);
        }

        @Override
        public @NotNull Inventory getInventory() {
            return inventory;
        }
    }

    // =========================================================================
    //  OUVERTURE
    // =========================================================================

    /**
     * /sauvegardes &lt;joueur&gt; : ouvre les sauvegardes du joueur, connecté ou déjà venu sur ce serveur (jamais de
     * recherche chez Mojang depuis le thread principal).
     */
    public void openFor(CommandSender sender, String name) {
        if (!(sender instanceof Player staff)) {
            MessageUtil.sendMessage(sender, config.getMessage("only_players"));
            return;
        }
        if (!staff.hasPermission(VIEW)) {
            MessageUtil.sendMessage(staff, config.getMessage("no_permission_command"));
            return;
        }
        OfflinePlayer target = resolve(name);
        if (target == null) {
            MessageUtil.sendMessage(staff, config.getMessage("history_unknown_player", "%player%", name));
            return;
        }
        openList(staff, target.getUniqueId(), target.getName() != null ? target.getName() : name, 0);
    }

    /** /sauvegardes sauver &lt;joueur&gt; : une sauvegarde de plus, à la main, d'un joueur connecté. */
    public void saveNow(CommandSender sender, String name) {
        if (!sender.hasPermission(RESTORE)) {
            MessageUtil.sendMessage(sender, config.getMessage("no_permission_command"));
            return;
        }
        PageHistory history = plugin.getPageHistory();
        if (history == null || !history.isEnabled()) {
            MessageUtil.sendMessage(sender, config.getMessage("history_disabled"));
            return;
        }
        Player target = Bukkit.getPlayerExact(name);
        if (target == null) {
            MessageUtil.sendMessage(sender, config.getMessage("sv_target_offline", "%player%", name));
            return;
        }
        boolean saved = plugin.getInventoryManager().recordManual(target);
        MessageUtil.sendMessage(sender, config.getMessage(saved ? "sv_saved" : "sv_save_busy", "%player%", target.getName()));
        if (saved) log.write(sender.getName(), "sauvegarde manuelle", "cible " + target.getName());
    }

    private static OfflinePlayer resolve(String name) {
        Player online = Bukkit.getPlayerExact(name);
        return online != null ? online : Bukkit.getOfflinePlayerIfCached(name);
    }

    /** Liste des sauvegardes de {@code target}, lue en base hors du thread principal puis ouverte au staff. */
    public void openList(Player staff, UUID target, String targetName, int listPage) {
        PageHistory history = plugin.getPageHistory();
        if (history == null || !history.isEnabled()) {
            MessageUtil.sendMessage(staff, config.getMessage("history_disabled"));
            return;
        }
        UUID staffId = staff.getUniqueId();
        history.list(target, listPage * PER_PAGE, PER_PAGE + 1).whenComplete((records, error) -> forStaff(staffId, viewer -> {
            if (error != null) {
                plugin.getLogger().log(Level.WARNING, "Lecture des sauvegardes de " + targetName + " échouée", error);
                MessageUtil.sendMessage(viewer, config.getMessage("history_failed"));
                return;
            }
            if (records.isEmpty() && listPage == 0) {
                MessageUtil.sendMessage(viewer, config.getMessage("sv_empty", "%player%", targetName));
                return;
            }
            new ListMenu(new Target(target, targetName), listPage, records).show(viewer);
        }));
    }

    private void openCopy(Player staff, ListMenu from, long id) {
        UUID staffId = staff.getUniqueId();
        plugin.getPageHistory().load(id).whenComplete((copy, error) -> forStaff(staffId, viewer -> {
            if (error != null || copy == null) {
                if (error != null) plugin.getLogger().log(Level.WARNING, "Lecture de la sauvegarde " + id + " échouée", error);
                MessageUtil.sendMessage(viewer, config.getMessage("history_failed"));
                return;
            }
            new WornMenu(from.target, copy, () -> openList(viewer, from.target.uuid(), from.target.name(), from.listPage)).show(viewer);
        }));
    }

    /** Suite d'une lecture en base, sur le thread principal, si le membre du staff est toujours là. */
    private void forStaff(UUID staffId, Consumer<Player> action) {
        if (!plugin.isEnabled()) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player staff = Bukkit.getPlayer(staffId);
            if (staff != null) action.accept(staff);
        });
    }

    // =========================================================================
    //  LES MENUS
    // =========================================================================

    /** Les sauvegardes d'un joueur, la plus récente d'abord. */
    private final class ListMenu extends Menu {
        final int listPage;
        final List<HistoryRecord> records;

        ListMenu(Target target, int listPage, List<HistoryRecord> records) {
            super(target);
            this.listPage = listPage;
            this.records = records;
        }

        @Override
        String title() {
            return config.getRawMessage("sv_title_list", "%player%", target.name()) + (listPage > 0 ? " &8(" + (listPage + 1) + ")" : "");
        }

        @Override
        void build() {
            for (int i = 0; i < Math.min(PER_PAGE, records.size()); i++) {
                HistoryRecord record = records.get(i);
                nav(CELLS[i], entry(record), staff -> openCopy(staff, this, record.id()));
            }
            if (listPage > 0) {
                nav(SLOT_PREVIOUS, plain(config.getHistoryMaterial("arrows", Material.ARROW), config.getRawMessage("sv_previous"),
                    config.getRawMessageList("sv_previous_lore", "%page%", String.valueOf(listPage))),
                    staff -> openList(staff, target.uuid(), target.name(), listPage - 1));
            }
            if (records.size() > PER_PAGE) {
                nav(SLOT_NEXT, plain(config.getHistoryMaterial("arrows", Material.ARROW), config.getRawMessage("sv_next"),
                    config.getRawMessageList("sv_next_lore", "%page%", String.valueOf(listPage + 2))),
                    staff -> openList(staff, target.uuid(), target.name(), listPage + 1));
            }
            exit(null);
        }

        private ItemStack entry(HistoryRecord record) {
            PageHistory.Reason reason = PageHistory.Reason.of(record.reason());
            List<String> facts = new ArrayList<>();
            facts.add(config.getRawMessage("sv_fact_date", "%date%", date(record.created())));
            if (record.world() != null) facts.add(config.getRawMessage("sv_fact_world", "%world%", record.world()));
            facts.add(config.getRawMessage("sv_fact_items", "%items%", String.valueOf(record.items()), "%slots%", String.valueOf(record.slots())));
            if (record.format() == HistoryRecord.FORMAT_BINARY) {
                facts.add(config.getRawMessage("sv_fact_xp", "%level%", String.valueOf(record.xpLevel())));
            }
            facts.add(config.getRawMessage("sv_fact_worn", "%worn%", String.valueOf(record.currentPage()), "%max%", String.valueOf(record.maxPages())));
            return plain(icon(reason), config.getRawMessage("sv_entry_name", "%ago%", ago(record.created())),
                lore(List.of(reasonLabel(record.reason())), facts, config.getRawMessage("sv_entry_clic")));
        }
    }

    /** Une sauvegarde : l'inventaire porté, l'armure et la main secondaire, et les boutons du reste. */
    private final class WornMenu extends Menu {
        final SnapshotCodec.Loaded copy;
        final Runnable back;

        WornMenu(Target target, SnapshotCodec.Loaded copy, Runnable back) {
            super(target);
            this.copy = copy;
            this.back = back;
        }

        @Override
        String title() {
            return config.getRawMessage("sv_title_worn", "%player%", target.name());
        }

        @Override
        void build() {
            ItemStack[] worn = copy.worn();
            grid(this, worn, 36, true);
            // Armure : casque en premier, comme à l'écran ; puis la main secondaire
            if (copy.armor() != null) {
                for (int i = 0; i < 4; i++) {
                    int armorIndex = 3 - i;
                    ItemStack piece = armorIndex < copy.armor().length ? copy.armor()[armorIndex] : null;
                    showItem(this, 36 + i, piece, "worn:armor:" + armorIndex);
                }
                showItem(this, 40, copy.offHand(), "worn:offhand");
            }
            SnapshotData.Extras extras = copy.extras();
            boolean canRestore = viewer.hasPermission(RESTORE);
            if (extras != null) {
                nav(43, plain(config.getHistoryMaterial("ender", Material.ENDER_CHEST), config.getRawMessage("sv_ender_name"),
                    lore(config.getRawMessageList("sv_ender_desc"), List.of(config.getRawMessage("sv_ender_fact", "%items%", String.valueOf(count(copy.ender())))),
                        config.getRawMessage("sv_ender_clic"))), staff -> new EnderMenu(target, copy, () -> show(staff)).show(staff));
                List<String> xpFacts = List.of(
                    config.getRawMessage("sv_xp_fact_level", "%level%", String.valueOf(extras.xpLevel())),
                    config.getRawMessage("sv_xp_fact_health", "%health%", String.valueOf(Math.round(extras.health())), "%food%", String.valueOf(extras.food())));
                if (canRestore) {
                    place(42, restoreButton(Material.EXPERIENCE_BOTTLE, "sv_xp", xpFacts, target),
                        staff -> askRestore(staff, target, copy, Kind.XP, 0, () -> show(staff), null));
                } else {
                    inventory.setItem(42, plain(Material.EXPERIENCE_BOTTLE, config.getRawMessage("sv_xp_name"),
                        lore(config.getRawMessageList("sv_xp_desc"), xpFacts, null)));
                }
            }
            exit(back);
            if (extras != null && extras.hasLocation()) {
                nav(44, plain(config.getHistoryMaterial("teleport", Material.ENDER_PEARL), config.getRawMessage("sv_teleport_name"),
                    lore(config.getRawMessageList("sv_teleport_desc"), List.of(
                        config.getRawMessage("sv_teleport_fact", "%world%", extras.world(), "%x%", String.valueOf(Math.round(extras.x())),
                            "%y%", String.valueOf(Math.round(extras.y())), "%z%", String.valueOf(Math.round(extras.z())))),
                        config.getRawMessage("sv_teleport_clic"))), staff -> teleport(staff, extras));
            }
            if (canRestore && worn != null) {
                place(46, restoreButton(config.getHistoryMaterial("restore_worn", Material.CHEST), "sv_worn", List.of(), target),
                    staff -> askRestore(staff, target, copy, Kind.WORN, copy.record().currentPage(), () -> show(staff), null));
            }
            List<Integer> numbers = pageNumbers(copy);
            if (!numbers.isEmpty()) {
                nav(52, plain(config.getHistoryMaterial("pages", Material.BOOK), config.getRawMessage("sv_pages_name"),
                    lore(config.getRawMessageList("sv_pages_desc"), List.of(config.getRawMessage("sv_pages_fact", "%count%", String.valueOf(numbers.size()))),
                        config.getRawMessage("sv_pages_clic"))), staff -> new PagesMenu(target, copy, numbers, () -> show(staff)).show(staff));
            }
        }
    }

    /** Les pages d'une sauvegarde : un bouton par page remplie. */
    private final class PagesMenu extends Menu {
        final SnapshotCodec.Loaded copy;
        final List<Integer> numbers;
        final Runnable back;
        private int listPage;

        PagesMenu(Target target, SnapshotCodec.Loaded copy, List<Integer> numbers, Runnable back) {
            super(target);
            this.copy = copy;
            this.numbers = numbers;
            this.back = back;
        }

        @Override
        String title() {
            return config.getRawMessage("sv_title_pages", "%player%", target.name());
        }

        @Override
        void build() {
            int pages = Math.max(1, (numbers.size() + PER_PAGE - 1) / PER_PAGE);
            listPage = Math.max(0, Math.min(listPage, pages - 1));
            for (int i = 0; i < PER_PAGE && listPage * PER_PAGE + i < numbers.size(); i++) {
                int index = listPage * PER_PAGE + i;
                int number = numbers.get(index);
                ItemStack[] page = copy.pages().get(number);
                boolean worn = number == copy.record().currentPage();
                ItemStack button = plain(config.getHistoryMaterial("page", Material.PAPER),
                    config.getRawMessage(worn ? "sv_page_name_worn" : "sv_page_name", "%page%", String.valueOf(number)),
                    lore(config.getRawMessageList("sv_page_desc"), List.of(config.getRawMessage("sv_page_fact",
                        "%slots%", String.valueOf(slots(page)), "%items%", String.valueOf(count(page)))), config.getRawMessage("sv_page_clic")));
                nav(CELLS[i], button, staff -> new PageView(target, copy, numbers, index, () -> show(staff)).show(staff));
            }
            if (listPage > 0) {
                nav(SLOT_PREVIOUS, plain(config.getHistoryMaterial("arrows", Material.ARROW), config.getRawMessage("sv_previous"),
                    config.getRawMessageList("sv_previous_lore", "%page%", String.valueOf(listPage))), staff -> {
                    listPage--;
                    show(staff);
                });
            }
            if (listPage < pages - 1) {
                nav(SLOT_NEXT, plain(config.getHistoryMaterial("arrows", Material.ARROW), config.getRawMessage("sv_next"),
                    config.getRawMessageList("sv_next_lore", "%page%", String.valueOf(listPage + 2))), staff -> {
                    listPage++;
                    show(staff);
                });
            }
            exit(back);
        }
    }

    /** Le contenu d'une page de la sauvegarde. */
    private final class PageView extends Menu {
        final SnapshotCodec.Loaded copy;
        final List<Integer> numbers;
        final int index;
        final Runnable back;

        PageView(Target target, SnapshotCodec.Loaded copy, List<Integer> numbers, int index, Runnable back) {
            super(target);
            this.copy = copy;
            this.numbers = numbers;
            this.index = index;
            this.back = back;
        }

        int number() {
            return numbers.get(index);
        }

        @Override
        String title() {
            return config.getRawMessage("sv_title_page", "%player%", target.name(), "%page%", String.valueOf(number()));
        }

        @Override
        void build() {
            grid(this, copy.pages().get(number()), 36, true);
            if (index > 0) {
                nav(47, plain(config.getHistoryMaterial("arrows", Material.ARROW), config.getRawMessage("sv_page_previous"), List.of()),
                    staff -> new PageView(target, copy, numbers, index - 1, back).show(staff));
            }
            if (index < numbers.size() - 1) {
                nav(51, plain(config.getHistoryMaterial("arrows", Material.ARROW), config.getRawMessage("sv_page_next"), List.of()),
                    staff -> new PageView(target, copy, numbers, index + 1, back).show(staff));
            }
            exit(back);
            if (viewer.hasPermission(RESTORE)) {
                place(46, restoreButton(config.getHistoryMaterial("restore_page", Material.WRITABLE_BOOK), "sv_page_restore",
                        List.of(), target, "%page%", String.valueOf(number())),
                    staff -> askRestore(staff, target, copy, Kind.PAGE, number(), () -> show(staff), null));
            }
        }
    }

    /** Le coffre de l'End de la sauvegarde. */
    private final class EnderMenu extends Menu {
        final SnapshotCodec.Loaded copy;
        final Runnable back;

        EnderMenu(Target target, SnapshotCodec.Loaded copy, Runnable back) {
            super(target);
            this.copy = copy;
            this.back = back;
        }

        @Override
        String title() {
            return config.getRawMessage("sv_title_ender", "%player%", target.name());
        }

        @Override
        void build() {
            grid(this, copy.ender(), Math.min(45, copy.ender() == null ? 0 : copy.ender().length), false);
            exit(back);
            if (viewer.hasPermission(RESTORE)) {
                place(46, restoreButton(config.getHistoryMaterial("restore_ender", Material.ENDER_CHEST), "sv_ender_restore", List.of(), target),
                    staff -> askRestore(staff, target, copy, Kind.ENDER, 0, () -> show(staff), null));
            }
        }
    }

    /**
     * Pose les objets d'une page (36 emplacements : les trois lignes du haut sont l'inventaire du joueur, la barre
     * d'action est en dessous, comme à l'écran) ou d'un coffre (27 emplacements, dans l'ordre).
     */
    private void grid(Menu menu, ItemStack[] items, int size, boolean pageLayout) {
        if (items == null) return;
        for (int slot = 0; slot < Math.min(size, items.length); slot++) {
            int display = pageLayout ? (slot < 9 ? 27 + slot : slot - 9) : slot;
            showItem(menu, display, items[slot], "slot:" + slot);
        }
    }

    /** Un objet de la sauvegarde ; un clic en donne une copie au staff. */
    private void showItem(Menu menu, int display, ItemStack item, String where) {
        if (item == null || item.isEmpty()) return;
        menu.place(display, item.clone(), staff -> copyItem(staff, menu.target, item, where));
    }

    // =========================================================================
    //  ACTIONS
    // =========================================================================

    /**
     * Personne ne se rend ses propres sauvegardes, sauf si history.restore_self le permet à tous ou avec la permission de
     * l'administration. Vrai si c'est refusé : le membre du staff lit alors à qui demander.
     */
    private boolean refusedToSelf(Player staff, Target target) {
        if (!target.uuid().equals(staff.getUniqueId()) || config.isHistoryRestoreSelf() || staff.hasPermission(RESTORE_SELF)) return false;
        MessageUtil.sendMessage(staff, config.getMessage("sv_restore_self"));
        sound(staff, "deny");
        return true;
    }

    /** Copie d'un objet de la sauvegarde dans l'inventaire du membre du staff. */
    private void copyItem(Player staff, Target target, ItemStack item, String where) {
        if (!staff.hasPermission(RESTORE) || refusedToSelf(staff, target)) return;
        // Une pile entière dans un emplacement vide, ou rien
        if (staff.getInventory().firstEmpty() < 0) {
            MessageUtil.sendMessage(staff, config.getMessage("history_copy_no_room"));
            return;
        }
        staff.getInventory().addItem(item.clone());
        log.write(staff.getName(), "copie d'objet", item.getAmount() + "x " + item.getType() + ", " + where + " de " + target.name());
        MessageUtil.sendMessage(staff, config.getMessage("history_copied", "%amount%", String.valueOf(item.getAmount())),
            "%item%", item.effectiveName());
    }

    private void teleport(Player staff, SnapshotData.Extras extras) {
        World world = extras.world() == null ? null : Bukkit.getWorld(extras.world());
        if (world == null) {
            MessageUtil.sendMessage(staff, config.getMessage("sv_teleport_failed", "%world%", String.valueOf(extras.world())));
            return;
        }
        UUID staffId = staff.getUniqueId();
        Location at = new Location(world, extras.x(), extras.y(), extras.z(), extras.yaw(), extras.pitch());
        staff.closeInventory();
        staff.teleportAsync(at).thenAccept(done -> forStaff(staffId, viewer -> MessageUtil.sendMessage(viewer,
            config.getMessage(done ? "sv_teleported" : "sv_teleport_failed", "%world%", extras.world()))));
        log.write(staff.getName(), "téléportation à une sauvegarde", extras.world() + " " + Math.round(extras.x()) + " "
            + Math.round(extras.y()) + " " + Math.round(extras.z()));
    }

    /** Dialogue de confirmation d'une restauration, puis exécution. */
    private void askRestore(Player staff, Target target, SnapshotCodec.Loaded copy, Kind kind, int page, Runnable back, String error) {
        if (!staff.hasPermission(RESTORE) || refusedToSelf(staff, target)) return;
        if (Bukkit.getPlayer(target.uuid()) == null) {
            MessageUtil.sendMessage(staff, config.getMessage("sv_target_offline", "%player%", target.name()));
            return;
        }
        HistoryRecord record = copy.record();
        String what = what(kind, page);
        String[] pairs = {"%what%", what, "%player%", target.name(), "%date%", date(record.created()), "%ago%", ago(record.created()),
            "%reason%", reasonLabel(record.reason())};
        boolean opened = dialog.open(staff, config.getRawMessage("sv_dialog_title", pairs), config.getRawMessageList("sv_dialog_body", pairs),
            error == null ? null : error, (viewer, justification) -> {
                if (justification.isEmpty()) {
                    askRestore(viewer, target, copy, kind, page, back, config.getRawMessage("sv_dialog_error"));
                    return;
                }
                restore(viewer, target, copy, kind, page, justification);
            }, () -> back.run());
        if (!opened) MessageUtil.sendMessage(staff, config.getMessage("sv_dialog_unsupported"));
    }

    private void restore(Player staff, Target target, SnapshotCodec.Loaded copy, Kind kind, int page, String justification) {
        if (!staff.hasPermission(RESTORE) || refusedToSelf(staff, target)) return;
        InventoryManager manager = plugin.getInventoryManager();
        UUID staffId = staff.getUniqueId();
        SnapshotData.Extras extras = copy.extras();
        var future = switch (kind) {
            case WORN -> manager.restoreWorn(target.uuid(), page, copy.worn() == null ? new ItemStack[PlayerInventoryData.PAGE_SIZE] : copy.worn(),
                copy.armor(), copy.offHand());
            case PAGE -> manager.restorePage(target.uuid(), page, copy.pages().get(page) == null
                ? new ItemStack[PlayerInventoryData.PAGE_SIZE] : copy.pages().get(page));
            case ENDER -> manager.restoreEnderChest(target.uuid(), copy.ender() == null ? new ItemStack[0] : copy.ender());
            case XP -> manager.restoreExperience(target.uuid(), extras == null ? 0 : extras.xpLevel(), extras == null ? 0f : extras.xpProgress());
        };
        String what = what(kind, page);
        HistoryRecord record = copy.record();
        future.thenAccept(result -> {
            // Le journal garde la tentative, réussie ou non, avec la justification
            log.write(staff.getName(), "restauration de " + what, "cible " + target.name() + ", sauvegarde #" + record.id() + " du "
                + date(record.created()) + " (" + record.reason() + "), résultat " + result.name().toLowerCase(Locale.ROOT)
                + ", justification : " + justification);
            forStaff(staffId, viewer -> {
                String key = switch (result) {
                    case DONE -> "sv_restore_done";
                    case OFFLINE -> "sv_target_offline";
                    case BUSY -> "sv_restore_busy";
                    case REFUSED -> "sv_restore_refused";
                    case NO_HISTORY -> "sv_restore_nohistory";
                    case FAILED -> "sv_restore_failed";
                };
                MessageUtil.sendMessage(viewer, config.getMessage(key, "%what%", what, "%player%", target.name()));
                sound(viewer, result == InventoryManager.RestoreResult.DONE ? "success" : "deny");
            });
        });
    }

    private String what(Kind kind, int page) {
        return switch (kind) {
            case WORN -> config.getRawMessage("sv_what_worn_page", "%page%", String.valueOf(page));
            case PAGE -> config.getRawMessage("sv_what_page", "%page%", String.valueOf(page));
            case ENDER -> config.getRawMessage("sv_what_ender");
            case XP -> config.getRawMessage("sv_what_xp");
        };
    }

    // =========================================================================
    //  CLICS
    // =========================================================================

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof Menu menu)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player staff) || event.getClickedInventory() != event.getView().getTopInventory()) return;
        // Clics simples seulement : un double clic ou une touche ne déclenche jamais deux actions
        ClickType type = event.getClick();
        if (type != ClickType.LEFT && type != ClickType.RIGHT && type != ClickType.SHIFT_LEFT && type != ClickType.SHIFT_RIGHT) return;
        if (!staff.hasPermission(VIEW)) {
            staff.closeInventory();
            return;
        }
        int slot = event.getRawSlot();
        // Un inventaire ne s'ouvre ni ne se ferme pendant le traitement d'un clic
        UUID staffId = staff.getUniqueId();
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player online = Bukkit.getPlayer(staffId);
            if (online != null && online.getOpenInventory().getTopInventory().getHolder(false) == menu) menu.click(online, slot);
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof Menu) event.setCancelled(true);
    }

    // =========================================================================
    //  OBJETS DU MENU
    // =========================================================================

    private void sound(Player player, String name) {
        if (name == null) return;
        String fallback = switch (name) {
            case "navigate" -> "ITEM_BOOK_PAGE_TURN;0.8;1.0";
            case "success" -> "ENTITY_EXPERIENCE_ORB_PICKUP;0.35;1.2";
            case "deny" -> "ENTITY_VILLAGER_NO;0.6;1.0";
            default -> "UI_BUTTON_CLICK;0.25;1.0";
        };
        ConfigManager.SoundSpec spec = config.getMenuSound(name, fallback);
        if (spec != null) player.playSound(player.getLocation(), spec.sound(), spec.volume(), spec.pitch());
    }

    /**
     * Bouton de restauration décrit par {@code prefix}-name, -desc et -clic dans messages.yml ; sans clic possible
     * (joueur hors ligne), il le dit à la place de l'indice.
     */
    private ItemStack restoreButton(Material material, String prefix, List<String> facts, Target target, String... pairs) {
        String[] replacements = new String[pairs.length + 2];
        System.arraycopy(pairs, 0, replacements, 0, pairs.length);
        replacements[pairs.length] = "%player%";
        replacements[pairs.length + 1] = target.name();
        boolean online = Bukkit.getPlayer(target.uuid()) != null;
        List<String> all = new ArrayList<>(facts);
        if (!online) all.add(config.getRawMessage("sv_offline_fact"));
        return plain(material, config.getRawMessage(prefix + "_name", replacements),
            lore(config.getRawMessageList(prefix + "_desc", replacements), all, online ? config.getRawMessage(prefix + "_clic", replacements) : null));
    }

    private Material icon(PageHistory.Reason reason) {
        return config.getHistoryIcon(reason == null ? "periodic" : reason.key());
    }

    private String reasonLabel(String key) {
        return config.getRawMessage("sv_reason_" + key);
    }

    private String ago(long created) {
        return TimeAgo.format(System.currentTimeMillis() - created, config.getRawMessage("sv_ago_now"), config.getRawMessage("sv_ago_minutes"),
            config.getRawMessage("sv_ago_hours"), config.getRawMessage("sv_ago_days"));
    }

    private String date(long millis) {
        return new SimpleDateFormat(config.getHistoryDateFormat()).format(new Date(millis));
    }

    /**
     * Texte d'un objet de menu : une ligne vide, la description (« « phrase » » en gris), les faits utiles, puis
     * l'indice de clic. Chaque partie vide est omise avec sa ligne de séparation.
     */
    private List<String> lore(List<String> description, List<String> facts, String hint) {
        List<String> lines = new ArrayList<>();
        lines.add("");
        List<String> described = new ArrayList<>();
        List<String> full = description.stream().filter(l -> l != null && !l.isBlank()).toList();
        for (int i = 0; i < full.size(); i++) {
            String line = full.get(i);
            if (!line.startsWith("&")) line = "&7" + line;
            if (i == 0) line = config.getRawMessage("sv_desc_start") + line;
            if (i == full.size() - 1) line = line + config.getRawMessage("sv_desc_end");
            described.add(line);
        }
        lines.addAll(described);
        if (!facts.isEmpty()) {
            if (!described.isEmpty()) lines.add("");
            lines.addAll(facts);
        }
        if (hint != null && !hint.isEmpty()) {
            if (lines.size() > 1) lines.add("");
            lines.add(hint);
        }
        return lines;
    }

    private static ItemStack plain(Material material, String name, List<String> lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(MessageUtil.itemText(name));
        meta.lore(lore.isEmpty() ? null : MessageUtil.itemLines(lore));
        meta.addItemFlags(HIDDEN);
        item.setItemMeta(meta);
        return item;
    }

    private static boolean empty(ItemStack item) {
        return item == null || item.getType().isAir();
    }

    /** Numéros des pages de la sauvegarde qui ont un contenu, plus la page portée. */
    private static List<Integer> pageNumbers(SnapshotCodec.Loaded copy) {
        List<Integer> numbers = new ArrayList<>();
        for (var page : copy.pages().entrySet()) {
            if (page.getKey() == copy.record().currentPage() || slots(page.getValue()) > 0) numbers.add(page.getKey());
        }
        return numbers;
    }

    private static int slots(ItemStack[] items) {
        int slots = 0;
        if (items != null) {
            for (ItemStack item : items) if (item != null && !item.isEmpty()) slots++;
        }
        return slots;
    }

    private static int count(ItemStack[] items) {
        int count = 0;
        if (items != null) {
            for (ItemStack item : items) if (item != null && !item.isEmpty()) count += item.getAmount();
        }
        return count;
    }
}
