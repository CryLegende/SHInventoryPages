package org.Cry_Legende.sHInventoryPages.inventory;

import org.Cry_Legende.sHInventoryPages.SHInventoryPages;
import org.Cry_Legende.sHInventoryPages.api.ISHInventoryPagesAPI;
import org.Cry_Legende.sHInventoryPages.api.PageTake;
import org.Cry_Legende.sHInventoryPages.api.event.PlayerItemsStoredEvent;
import org.Cry_Legende.sHInventoryPages.api.event.PlayerPageSwitchEvent;
import org.Cry_Legende.sHInventoryPages.config.ConfigManager;
import org.Cry_Legende.sHInventoryPages.database.DatabaseManager;
import org.Cry_Legende.sHInventoryPages.database.NetworkDump;
import org.Cry_Legende.sHInventoryPages.database.NetworkLoad;
import org.Cry_Legende.sHInventoryPages.database.PageSettingsRow;
import org.Cry_Legende.sHInventoryPages.database.SessionSupersededException;
import org.Cry_Legende.sHInventoryPages.history.PageHistory;
import org.Cry_Legende.sHInventoryPages.network.NetworkSync;
import org.Cry_Legende.sHInventoryPages.protection.PickupRules;
import org.Cry_Legende.sHInventoryPages.util.ItemCodec;
import org.Cry_Legende.sHInventoryPages.util.MessageUtil;
import io.papermc.paper.datacomponent.DataComponentType;
import io.papermc.paper.datacomponent.DataComponentTypes;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Item;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntConsumer;
import java.util.function.IntUnaryOperator;
import java.util.function.ToIntFunction;
import java.util.logging.Level;

import static org.Cry_Legende.sHInventoryPages.inventory.PlayerInventoryData.PAGE_SIZE;

/**
 * Cœur du plugin : chargement et sauvegarde des pages, changement de page, rangement des objets (inventaire
 * porté puis pages suivantes), sélecteur de pages et API.
 *
 * <p>Tout ce qui touche aux inventaires et au cache s'exécute sur le thread principal. La base de données tourne
 * sur l'exécuteur du plugin, avec une file par joueur : ses lectures et écritures passent dans l'ordre où elles ont
 * été demandées, et chaque écriture part d'une copie prise sur le thread principal.</p>
 *
 * <p>L'inventaire porté fait foi pour la page courante. Le sélecteur porte le numéro de la page que représente
 * l'inventaire porté ; il est enregistré par Minecraft avec cet inventaire, si bien qu'après un arrêt brutal, ou
 * après qu'un autre plugin a remis un ancien inventaire complet, on sait à quelle page correspond l'inventaire
 * retrouvé. Une page n'est jamais renumérotée.</p>
 */
public class InventoryManager implements ISHInventoryPagesAPI {

    private static final int MAX_LOAD_ATTEMPTS = 3;
    /** Délai de ramassage d'un objet que personne ne peut ramasser (ItemEntity#setNeverPickUp). */
    public static final int NEVER_PICKUP_DELAY = Short.MAX_VALUE;
    /** Objets différents réservés à la fois (chacun regroupe ses parts) ; au-delà, le plus ancien est oublié. */
    private static final int MAX_RESERVATION_ITEMS = 64;

    private final SHInventoryPages plugin;
    private final ConfigManager config;
    private final Executor dbExecutor;
    private final NamespacedKey switcherKey;
    private final NamespacedKey pageKey;

    private final Map<UUID, PlayerInventoryData> cache = new ConcurrentHashMap<>();
    private final Map<UUID, Set<String>> apiBlocks = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<?>> dbQueues = new ConcurrentHashMap<>();
    private final Map<UUID, Object> loadTokens = new ConcurrentHashMap<>();

    // Concurrentes : avec les ticks de mondes en parallèle (DivineMC), ramassages et objets posés au sol arrivent sur le
    // fil du monde du joueur. Les entrées d'un joueur ne sont touchées que par le fil de son monde.
    private final Set<UUID> deferredSaves = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Integer> lastSwitchTick = new ConcurrentHashMap<>();
    private final Map<UUID, Deque<Reservation>> reservations = new ConcurrentHashMap<>();
    /**
     * Joueurs dont l'inventaire porté est en train d'être remplacé par une autre page. Un ensemble par joueur : avec
     * les mondes tiqués en parallèle, deux joueurs de mondes différents peuvent changer de page dans le même tick.
     */
    private final Set<UUID> switching = ConcurrentHashMap.newKeySet();
    /** Joueurs dont le nombre de pages a changé alors que leur page portée ne pouvait pas encore être quittée. */
    private final Set<UUID> pendingPageCounts = ConcurrentHashMap.newKeySet();

    private volatile int switcherSlot;
    private Material switcherMaterial;
    private String switcherName;
    private String switcherNamedName;
    private List<String> switcherLore;
    private boolean amountEqualsPage;
    private int fixedAmount;
    private boolean enchantGlow;
    private Material barrierMaterial;
    private String barrierName;
    private List<String> barrierLore;
    private Set<String> blacklistedWorlds;
    private boolean saveOnPageSwitch;
    private boolean savePlayerFileOnSwitch;
    private int switchCooldownTicks;
    private ConfigManager.SoundSpec switchSound;
    private ConfigManager.SoundSpec failSound;
    private Sound overflowSound;
    private float overflowVolume;
    private float overflowPitch;
    private final OverflowNotices notices;
    /** Objets donnés qui n'ont trouvé de place nulle part : ils attendent une place libre (overflow.set_aside). */
    private final AsideItems aside = new AsideItems();
    private volatile boolean asideEnabled;
    private volatile int asideMaxStacks;
    /** Plugins dont un objet posé aux pieds d'un joueur, sans propriétaire, lui est adressé (overflow.set_aside.plugins). */
    private volatile Set<String> asidePlugins = Set.of();
    private int reservationTicks;
    private long deferredSaveTicks;
    private long endOfSessionRetryMillis;
    private DeathMode deathMode;
    private volatile boolean overflowEnabled;
    private volatile double overflowRadius;
    private volatile boolean captureBrokenBlocks;
    private volatile double lootRadius;
    private volatile double explosionRadius;
    private volatile double feetRadius;
    private volatile Set<String> ignoredPlugins = Set.of();
    private volatile List<String> ignoredClasses = List.of();
    private volatile boolean pickupIntoPages;
    /** Règles de ramassage du plugin de protection installé (WorldGuard), lues par le ramassage vers les pages. */
    private volatile PickupRules pickupRules = PickupRules.NONE;
    /**
     * Joueurs dont les pages n'ont rien pu prendre au dernier ramassage : tick jusqu'auquel on ne réessaie pas. Un
     * joueur aux pages pleines qui reste sur des objets toucherait chacun d'eux à chaque tick.
     */
    private final Map<UUID, Integer> pickupBackoff = new ConcurrentHashMap<>();
    private static final int PICKUP_BACKOFF_TICKS = 20;

    /** Arrêt en cours : les nouveaux essais d'écriture cessent et ce qui n'est pas écrit part sur disque. */
    private volatile boolean shuttingDown;
    private final java.util.concurrent.CountDownLatch shutdownSignal = new java.util.concurrent.CountDownLatch(1);
    /** Copies déjà gardées sur disque (jamais deux fichiers pour la même écriture). */
    private final Set<PlayerInventoryData> dumped = ConcurrentHashMap.newKeySet();
    /** Joueurs dont un enregistrement aligné (fichier joueur + base) est programmé. */
    private final Set<UUID> alignedPending = ConcurrentHashMap.newKeySet();
    /** Tick du dernier enregistrement aligné de chaque joueur. */
    private final Map<UUID, Integer> lastAlignedSave = new ConcurrentHashMap<>();
    private static final int ALIGNED_SAVE_SPACING_TICKS = 20;
    /** Fichiers de secours repris à la connexion, retirés quand une écriture validée couvre leurs pages. */
    private final Map<UUID, List<PendingDump>> pendingDumps = new ConcurrentHashMap<>();
    /** Écritures de dernier recours (fin de session, reprise de secours) pas encore terminées : attendues à l'arrêt. */
    private final Set<PendingSave> inFlightCritical = ConcurrentHashMap.newKeySet();
    /** Écritures validées dont le traitement (versions, fichiers de secours) n'a pas encore eu lieu : repris à l'arrêt. */
    private final Set<Commit> unprocessedCommits = ConcurrentHashMap.newKeySet();
    /** Copie de secours écrite pour une copie (thread de la base vers thread principal). */
    private final Map<PlayerInventoryData, DumpRef> dumpFiles = new ConcurrentHashMap<>();

    /** Fichiers de secours écrits pendant une session, à inscrire avant toute validation postérieure. */
    private final java.util.concurrent.ConcurrentLinkedQueue<DumpRegistration> unregisteredDumps =
        new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** Page portée mise de côté pendant une opération sur toutes les pages (applyToStoredPages). */
    private final Map<UUID, ItemStack[]> swapWorn = new ConcurrentHashMap<>();

    /** Historique des pages (copies gardées en base), null tant que le plugin ne l'a pas démarré. */
    private volatile PageHistory history;

    // Mode réseau (null sur un serveur seul : rien ci-dessous ne sert alors)
    private volatile NetworkSync network;
    /** Joueurs dont le PlayerQuitEvent est en cours : le départ confié à SHNetwork attend le nôtre (MONITOR). */
    private final Set<UUID> quitting = ConcurrentHashMap.newKeySet();
    /** Écriture de départ déjà lancée, pas encore réclamée par SHNetwork. */
    private final Map<UUID, CompletableFuture<Void>> departureResults = new ConcurrentHashMap<>();
    /** Départ réclamé par SHNetwork avant que notre écouteur de départ soit passé. */
    private final Map<UUID, CompletableFuture<Void>> departureWaiters = new ConcurrentHashMap<>();

    private record DumpRegistration(UUID uuid, PendingDump dump) {
    }

    /** Écriture validée en attente de traitement sur le thread principal. */
    private record Commit(PlayerInventoryData data, Map<Integer, Integer> versions) {
    }

    /** Écriture soumise : les données vivantes, la copie écrite et son résultat. */
    private record PendingSave(PlayerInventoryData data, PlayerInventoryData snapshot, CompletableFuture<Void> future) {
    }

    /** Copie de secours reprise, et version de chaque page restaurée qu'une écriture validée doit couvrir. */
    private record PendingDump(DumpRef ref, Map<Integer, Integer> versions) {
    }

    /** Copie de secours : un fichier de unsaved/ ou, en mode réseau, une ligne de shinventorypages_unsaved. */
    private record DumpRef(File file, long rowId) {
        static DumpRef of(File file) {
            return new DumpRef(file, -1L);
        }

        static DumpRef row(long id) {
            return new DumpRef(null, id);
        }

        boolean isRow() {
            return file == null;
        }

        String describe() {
            return isRow() ? "ligne " + rowId + " de shinventorypages_unsaved" : file.getPath();
        }
    }

    /** Copie de secours d'une session dépassée par un autre serveur : refusée sans « force ». */
    private static final class SupersededDumpException extends Exception {
        SupersededDumpException(String message) {
            super(message);
        }
    }

    /** Objets d'une mort : que deviennent les pages. */
    public enum DeathMode {CURRENT, ALL, NONE}

    /** Place gardée dans l'inventaire porté pour des objets laissés au ramassage vanilla. */
    private static final class Reservation {
        final ItemStack item;
        /** Parts {quantité, tick} : chacune expire à son heure, jamais repoussée par les suivantes. */
        final Deque<int[]> parts = new ArrayDeque<>();

        Reservation(ItemStack item) {
            this.item = item;
        }

        int total() {
            int total = 0;
            for (int[] part : parts) total += part[0];
            return total;
        }
    }

    /** Où sont allés les objets d'un rangement. */
    private record Placement(int live, int stored, int firstPage) {
        static final Placement NONE = new Placement(0, 0, -1);

        int total() {
            return live + stored;
        }
    }

    public InventoryManager(SHInventoryPages plugin, Executor dbExecutor) {
        this.plugin = plugin;
        this.config = plugin.getConfigManager();
        this.dbExecutor = dbExecutor;
        this.switcherKey = new NamespacedKey(plugin, "is_switcher");
        this.pageKey = new NamespacedKey(plugin, "page");
        this.notices = new OverflowNotices(config);
        updateSettingsFromConfig();
    }

    public void updateSettingsFromConfig() {
        this.switcherSlot = config.getSwitcherSlot();
        this.switcherMaterial = config.getSwitcherItemMaterial();
        this.switcherName = config.getSwitcherItemName();
        this.switcherNamedName = config.getSwitcherItemNamedName();
        this.switcherLore = config.getSwitcherItemLore();
        this.amountEqualsPage = config.isAmountEqualsPage();
        this.fixedAmount = config.getFixedAmount();
        this.enchantGlow = config.hasEnchantGlow();
        this.barrierMaterial = config.getBarrierItemMaterial();
        this.barrierName = config.getBarrierItemName();
        this.barrierLore = config.getBarrierItemLore();
        this.blacklistedWorlds = new HashSet<>(config.getBlacklistedWorlds());
        this.saveOnPageSwitch = config.saveOnPageSwitch();
        this.savePlayerFileOnSwitch = config.saveVanillaDataOnPageSwitch();
        this.switchCooldownTicks = config.getSwitchCooldownTicks();
        boolean sounds = config.soundsEnabled();
        this.switchSound = sounds ? config.getSwitchPageSound() : null;
        this.failSound = sounds ? config.getSwitchFailSound() : null;
        this.overflowSound = sounds ? config.getOverflowSound() : null;
        this.overflowVolume = config.getOverflowSoundVolume();
        this.overflowPitch = config.getOverflowSoundPitch();
        notices.configure(config.getOverflowNoticeCooldownTicks(), config.isOverflowNoticeActionBar());
        this.reservationTicks = config.getOverflowReservationTicks();
        this.deferredSaveTicks = config.getDeferredSaveTicks();
        this.endOfSessionRetryMillis = config.getEndOfSessionRetrySeconds() * 1000L;
        this.deathMode = config.getDeathDropMode();
        this.overflowEnabled = config.isOverflowEnabled();
        this.overflowRadius = config.getOverflowCaptureRadius();
        this.captureBrokenBlocks = config.isCaptureBrokenBlockDrops();
        this.lootRadius = config.getOverflowLootRadius();
        this.explosionRadius = config.getOverflowExplosionRadius();
        this.feetRadius = config.getOverflowFeetRadius();
        this.pickupIntoPages = config.isPickupIntoPages();
        Set<String> ignored = new HashSet<>();
        List<String> classes = new ArrayList<>();
        for (String entry : config.getOverflowIgnoredPlugins()) {
            // Avec un point : classe ou paquet (une seule mécanique d'un plugin), sinon nom de plugin
            if (entry.indexOf('.') >= 0) classes.add(entry);
            else ignored.add(entry.toLowerCase(java.util.Locale.ROOT));
        }
        this.ignoredPlugins = Set.copyOf(ignored);
        this.ignoredClasses = List.copyOf(classes);
        this.asideEnabled = config.isSetAsideEnabled();
        this.asideMaxStacks = config.getSetAsideMaxStacks();
        Set<String> givers = new HashSet<>();
        for (String entry : config.getSetAsidePlugins()) givers.add(entry.toLowerCase(java.util.Locale.ROOT));
        this.asidePlugins = Set.copyOf(givers);
    }

    public double getFeetRadius() {
        return feetRadius;
    }

    public void setHistory(PageHistory history) {
        this.history = history;
    }

    /** Sauvegarde du joueur dans l'historique ; la page portée doit avoir été capturée juste avant. Sur son fil. */
    private void recordHistory(Player player, PlayerInventoryData data, PageHistory.Reason reason) {
        PageHistory pageHistory = history;
        if (pageHistory == null || !pageHistory.isEnabled()) return;
        pageHistory.record(player, data, data.copyAllPages(), reason);
    }

    /** Changement de monde : sauvegarde de ce que le joueur porte à son arrivée (tick suivant l'événement). */
    public void recordWorldChange(Player player) {
        PlayerInventoryData data = cache.get(player.getUniqueId());
        if (data == null || switching.contains(player.getUniqueId()) || player.isDead()) return;
        captureLive(player, data);
        recordHistory(player, data, PageHistory.Reason.WORLD);
    }

    /** Sauvegarde demandée par le staff ; faux si le joueur n'est pas chargé ou en plein changement de page. */
    public boolean recordManual(Player player) {
        PlayerInventoryData data = cache.get(player.getUniqueId());
        if (data == null || switching.contains(player.getUniqueId()) || player.isDead()) return false;
        captureLive(player, data);
        recordHistory(player, data, PageHistory.Reason.MANUAL);
        return true;
    }

    /** Sauvegarde périodique (history.periodic_minutes) des joueurs chargés ; une sauvegarde identique à la précédente n'est pas gardée. */
    public void recordPeriodicHistory() {
        int index = 0;
        for (UUID uuid : new ArrayList<>(cache.keySet())) {
            PlayerInventoryData known = cache.get(uuid);
            if (known == null) continue;
            // Étalées sur une seconde, comme la sauvegarde automatique
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                PlayerInventoryData data = cache.get(uuid);
                Player player = Bukkit.getPlayer(uuid);
                if (data == null || player == null || switching.contains(uuid) || player.isDead()) return;
                captureLive(player, data);
                recordHistory(player, data, PageHistory.Reason.PERIODIC);
            }, index++ % 20);
        }
    }

    public void setPickupRules(PickupRules rules) {
        this.pickupRules = rules != null ? rules : PickupRules.NONE;
    }

    /** Plugin dont les objets posés au sol ne sont jamais des dons (configuration overflow.ignored_plugins). */
    public boolean isIgnoredPlugin(String pluginName) {
        return ignoredPlugins.contains(pluginName.toLowerCase(java.util.Locale.ROOT));
    }

    /** Classe (ou préfixe de paquet) d'ignored_plugins : un appel de ce code dans la pile n'est jamais un don. */
    public boolean isIgnoredClass(String className) {
        if (ignoredClasses.isEmpty()) return false;
        for (String prefix : ignoredClasses) {
            if (className.startsWith(prefix)) return true;
        }
        return false;
    }

    // =========================================================================
    //  CHARGEMENT
    // =========================================================================

    /** Active le mode réseau (SHNetwork présent, base partagée) : voir {@link NetworkSync}. */
    public void setNetwork(NetworkSync network) {
        this.network = network;
    }

    public void loadPlayerData(Player player) {
        Object token = new Object();
        loadTokens.put(player.getUniqueId(), token);
        beginLoad(player, token);
    }

    /**
     * Connexion d'un joueur. Sur un serveur seul, les pages se chargent tout de suite. En mode réseau elles
     * attendent que le serveur de départ ait validé les siennes en base (barrière de SHNetwork) et que HuskSync ait
     * appliqué l'inventaire porté : lire l'un ou l'autre trop tôt chargerait des pages périmées ou ferait capturer
     * l'inventaire local périmé comme page portée. Le joueur est « en chargement » dans l'intervalle.
     */
    public void joinPlayer(Player player) {
        NetworkSync sync = network;
        if (sync == null) {
            loadPlayerData(player);
            return;
        }
        UUID uuid = player.getUniqueId();
        departureResults.remove(uuid);
        departureWaiters.remove(uuid);
        Object token = new Object();
        loadTokens.put(uuid, token);
        sync.awaitArrival(player).whenCompleteAsync((arrival, error) -> {
            if (!isCurrentLoad(player, token)) return;
            if (error != null) {
                plugin.getLogger().log(Level.WARNING, "Attente d'arrivée de " + player.getName() + " en échec, pages chargées quand même", error);
            } else if (arrival == NetworkSync.Arrival.SYNC_FAILED) {
                loadTokens.remove(uuid, token);
                plugin.getLogger().severe("CRITICAL: HuskSync n'a pas appliqué l'inventaire de " + player.getName()
                    + " dans le délai : pages non chargées, joueur déconnecté pour protéger les pages enregistrées.");
                player.kick(MessageUtil.component(config.getMessage("load_failed_kick")));
                return;
            } else if (arrival == NetworkSync.Arrival.UNCONFIRMED) {
                plugin.getLogger().warning("Départ de " + player.getName() + " non confirmé par l'autre serveur (arrêt brutal ou sauvegarde"
                    + " incomplète) : pages chargées depuis la base telles qu'elle les a.");
            }
            beginLoad(player, token);
        }, Bukkit.getScheduler().getMainThreadExecutor(plugin));
    }

    private void beginLoad(Player player, Object token) {
        PlayerInventory inv = player.getInventory();
        // Avant de poser la barrière : le sélecteur enregistré avec l'inventaire dit quelle page il représente
        Integer livePage = readPageStamp(inv.getItem(switcherSlot));
        for (int i = 0; i < PAGE_SIZE; i++) {
            if (i == switcherSlot || !isSwitcherItem(inv.getItem(i))) continue;
            // Emplacement du sélecteur changé pendant l'absence du joueur
            if (livePage == null) livePage = readPageStamp(inv.getItem(i));
            inv.setItem(i, null);
        }
        placeInSwitcherSlot(player, createBarrierItem(livePage));
        attemptLoad(player, 1, token, livePage);
    }

    /**
     * Vrai si ce chargement est toujours celui de la session en cours. Player.isOnline() ne suffit pas : il vaut
     * aussi true pour l'objet d'une session terminée dès que le joueur s'est reconnecté.
     */
    private boolean isCurrentLoad(Player player, Object token) {
        UUID uuid = player.getUniqueId();
        return loadTokens.get(uuid) == token && Bukkit.getPlayer(uuid) == player;
    }

    public boolean isLoading(Player player) {
        return loadTokens.containsKey(player.getUniqueId());
    }

    private void attemptLoad(Player player, int attempt, Object token, Integer livePage) {
        if (!isCurrentLoad(player, token)) return;
        UUID uuid = player.getUniqueId();
        int maxPossible = config.getMaxPossiblePages();
        queueDb(uuid, () -> {
            // Pages obtenues reprises dans la même opération que la lecture : rien ne peut les oublier entre-temps
            DatabaseManager db = plugin.getDatabaseManager();
            PlayerInventoryData pages = db.load(uuid, maxPossible);
            return new Loaded(pages, db.takeExtraPages(uuid), db.takeAside(uuid));
        })
            .whenCompleteAsync((loaded, error) -> {
                if (!isCurrentLoad(player, token)) {
                    // Chargement d'une session abandonnée : ce qu'il a lu n'a pas à rester en mémoire
                    forgetIfInactive(uuid);
                    return;
                }
                if (error == null) {
                    loadTokens.remove(uuid, token);
                    try {
                        applyLoadedData(player, loaded.pages(), loaded.extraPages(), loaded.aside(), livePage);
                    } catch (RuntimeException e) {
                        // État incertain : rien n'est gardé en cache (donc rien n'est sauvegardé) et le joueur
                        // est déconnecté ; la base et l'inventaire enregistré par Minecraft restent intacts
                        cache.remove(uuid);
                        plugin.getLogger().log(Level.SEVERE, "Error while applying loaded data for " + player.getName(), e);
                        player.kick(MessageUtil.component(config.getMessage("load_failed_kick")));
                    }
                    return;
                }
                plugin.getLogger().log(Level.WARNING, "Attempt " + attempt + "/" + MAX_LOAD_ATTEMPTS
                    + " failed to load data for " + player.getName(), error);
                if (attempt < MAX_LOAD_ATTEMPTS && plugin.isEnabled()) {
                    Bukkit.getScheduler().runTaskLater(plugin, () -> attemptLoad(player, attempt + 1, token, livePage), 20L * attempt);
                } else {
                    loadTokens.remove(uuid, token);
                    plugin.getLogger().severe("CRITICAL: Could not load inventory pages for " + player.getName()
                        + " after " + attempt + " attempts. Kicking to protect the stored pages.");
                    player.kick(MessageUtil.component(config.getMessage("load_failed_kick")));
                }
            }, Bukkit.getScheduler().getMainThreadExecutor(plugin));
    }

    /** Oublie l'état connu de la base pour un joueur sans session, dans l'ordre de sa file. */
    private void forgetIfInactive(UUID uuid) {
        queueDb(uuid, () -> {
            if (!cache.containsKey(uuid) && !loadTokens.containsKey(uuid)) plugin.getDatabaseManager().forget(uuid);
            return null;
        });
    }

    /**
     * Lecture d'un chargement : pages enregistrées (null s'il n'en a aucune), pages obtenues et objets mis de côté (null
     * s'ils sont illisibles ou que leur table manque).
     */
    private record Loaded(PlayerInventoryData pages, int extraPages, List<ItemStack> aside) {
    }

    private void applyLoadedData(Player player, PlayerInventoryData loaded, int extraPages, List<ItemStack> storedAside,
                                 Integer livePage) {
        UUID uuid = player.getUniqueId();
        // Avant tout rangement : les objets rendus au chargement peuvent déjà avoir à être mis de côté
        if (storedAside != null) loadAside(player, storedAside);
        int maxPages = pagesFor(extraPages);
        PlayerInventoryData data = loaded != null ? loaded : new PlayerInventoryData(uuid, maxPages);
        data.setExtraPages(extraPages);
        // La page que représente l'inventaire porté : celle du sélecteur, sinon celle de la base. Sa ligne en base,
        // même illisible, n'en est qu'une copie : l'inventaire vivant la remplace.
        int worn = data.getCurrentPage();
        if (loaded != null && livePage != null && livePage >= 1 && livePage <= data.getMaxPages()) {
            if (livePage != worn) {
                plugin.getLogger().warning("Page courante de " + player.getName() + " reprise du sélecteur ("
                    + livePage + ") et non de la base (" + worn + ") : arrêt brutal après un changement de page");
            }
            worn = livePage;
        }
        data.unlockPage(worn);
        data.setLoadedCurrentPage(worn);
        if (!data.lockedPagesView().isEmpty()) {
            plugin.getLogger().severe("Pages illisibles de " + player.getName() + " (verrouillées, intactes en base) : "
                + data.lockedPagesView());
        }
        data.setMaxPages(maxPages);
        applyPageSettings(data, plugin.getDatabaseManager().takePageSettings(uuid));
        int strayInterface = data.removeStoredItems(this::isSwitcherItem);
        if (strayInterface > 0) {
            plugin.getLogger().info(strayInterface + " sélecteur(s) retiré(s) des pages enregistrées de " + player.getName());
        }

        // Pages plus récentes que la base, gardées sur disque quand son dernier départ n'a pas pu être écrit
        List<DumpRef> unsaved = applyUnsaved(player, data, plugin.getDatabaseManager().takeNetworkLoad(uuid));

        cache.put(uuid, data);
        // L'inventaire porté fait foi pour la page courante, même devenue cachée
        captureLive(player, data);
        List<ItemStack> leftovers = data.splitOversizedStacks(switcherSlot);
        leftovers.addAll(data.drainStrayItems());
        boolean leftHidden = data.isCurrentPageHidden() && pagesOpen(player);
        if (leftHidden) leftovers.addAll(leaveHiddenPage(player, data));
        updateSwitcherItem(player);
        storeOrKeep(player, leftovers, "objets rendus au chargement");
        recordHistory(player, data, PageHistory.Reason.JOIN);
        // Changement forcé de page : fichier joueur et base ensemble
        if (leftHidden) alignedSave(player, data);
        // Pages reprises d'un fichier de secours : écrites tout de suite (réessayée comme une fin de session) ; chaque
        // fichier n'est retiré qu'une fois ses pages couvertes par une écriture validée, quelle qu'elle soit
        if (!unsaved.isEmpty()) submitSave(data, false, true);
    }

    /**
     * Fichier joueur de Minecraft et pages en base écrits dans le même tick après un changement de page. Au plus un
     * enregistrement du fichier par seconde et par joueur : une rafale de clics est regroupée en fin de seconde.
     */
    private void alignedSave(Player player, PlayerInventoryData data) {
        UUID uuid = player.getUniqueId();
        int now = Bukkit.getCurrentTick();
        Integer last = lastAlignedSave.get(uuid);
        if (last != null && now - last < ALIGNED_SAVE_SPACING_TICKS) {
            // Minuteur propre, jamais rattaché à une sauvegarde regroupée plus lointaine : écart borné à une seconde
            if (alignedPending.add(uuid) && plugin.isEnabled()) {
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (!alignedPending.remove(uuid)) return;
                    PlayerInventoryData current = cache.get(uuid);
                    Player online = Bukkit.getPlayer(uuid);
                    if (current != null && online != null) performAlignedSave(online, current);
                }, ALIGNED_SAVE_SPACING_TICKS - (now - last));
            }
            return;
        }
        performAlignedSave(player, data);
    }

    private void performAlignedSave(Player player, PlayerInventoryData data) {
        lastAlignedSave.put(player.getUniqueId(), Bukkit.getCurrentTick());
        captureLive(player, data);
        savePlayerFile(player);
        data.markAligned();
        saveSnapshot(data, false);
    }

    /** Fermeture d'un inventaire : la page courante est recapturée (copie toujours fraîche en mémoire). */
    public void captureIfLoaded(Player player) {
        PlayerInventoryData data = cache.get(player.getUniqueId());
        if (data != null && !switching.contains(player.getUniqueId()) && !player.isDead()) captureLive(player, data);
    }

    /**
     * La page portée n'est plus accessible (pages retirées) : elle reste enregistrée sous son numéro, cachée, et
     * le joueur porte la dernière page accessible. L'inventaire porté doit avoir été capturé juste avant.
     */
    private List<ItemStack> leaveHiddenPage(Player player, PlayerInventoryData data) {
        int hidden = data.getCurrentPage();
        int target = -1;
        for (int n = data.getMaxPages(); n >= 1; n--) {
            if (!data.isLocked(n)) {
                target = n;
                break;
            }
        }
        if (target < 0) return new ArrayList<>();
        Bukkit.getPluginManager().callEvent(new PlayerPageSwitchEvent(player, hidden, target, true));
        switching.add(player.getUniqueId());
        try {
            data.setCurrentPage(target);
            List<ItemStack> displaced = applyCurrentPage(player, data);
            updateSwitcherItem(player);
            plugin.getLogger().info("Page " + hidden + " de " + player.getName() + " cachée (pages autorisées : "
                + data.getMaxPages() + ") ; page portée : " + target);
            return displaced;
        } finally {
            switching.remove(player.getUniqueId());
        }
    }

    // =========================================================================
    //  DÉCONNEXION / SAUVEGARDE
    // =========================================================================

    /** Début du départ d'un joueur (PlayerQuitEvent, priorité la plus basse) : SHNetwork attendra notre écriture. */
    public void markQuitting(UUID uuid) {
        if (network != null) quitting.add(uuid);
    }

    public void unloadPlayerData(Player player) {
        UUID uuid = player.getUniqueId();
        try {
            unload(player, uuid);
        } finally {
            quitting.remove(uuid);
            NetworkSync sync = network;
            if (sync != null) sync.forget(uuid);
        }
    }

    private void unload(Player player, UUID uuid) {
        Player current = Bukkit.getPlayer(uuid);
        if (current != null && current != player) {
            // Objet d'une session terminée : le cache et les blocages appartiennent à la nouvelle session
            recordDeparture(uuid, CompletableFuture.completedFuture(null));
            return;
        }
        loadTokens.remove(uuid);
        PlayerInventoryData data = cache.get(uuid);
        ItemStack[] worn = swapWorn.remove(uuid);
        if (worn != null) {
            writeLive(player.getInventory(), worn);
            switching.remove(uuid);
        }
        // Capture avant de quitter le cache : un excédent corrigé peut encore être rangé dans les autres pages
        if (data != null) {
            captureLive(player, data);
            recordHistory(player, data, PageHistory.Reason.QUIT);
        }
        PageHistory pageHistory = history;
        if (pageHistory != null) pageHistory.forget(uuid);
        cache.remove(uuid);
        apiBlocks.remove(uuid);
        deferredSaves.remove(uuid);
        lastSwitchTick.remove(uuid);
        lastAlignedSave.remove(uuid);
        alignedPending.remove(uuid);
        notices.forget(uuid);
        reservations.remove(uuid);
        pickupBackoff.remove(uuid);
        pendingPageCounts.remove(uuid);
        if (data == null) {
            // Chargement échoué ou pas encore fini : surtout ne rien écrire par-dessus la base (une copie de secours
            // reprise reste sur disque tant qu'aucune écriture ne l'a couverte)
            aside.discard(uuid);
            asideFullWarned.remove(uuid);
            forgetIfInactive(uuid);
            recordDeparture(uuid, CompletableFuture.completedFuture(null));
            return;
        }
        // Objets mis de côté : la liste quitte la mémoire, sa dernière version passe dans la file avant les pages de fin de
        // session ; la prochaine lecture (même file) la verra, et le départ attendu par un autre serveur la couvre
        AsideItems.Pending last = aside.remove(uuid);
        if (last != null) queueAsideWrite(last);
        asideFullWarned.remove(uuid);
        recordDeparture(uuid, saveSnapshot(data, true));
    }

    // =========================================================================
    //  DÉPART EN MODE RÉSEAU
    // =========================================================================

    /**
     * Garde l'écriture de fin de session pour SHNetwork, dans l'ordre où les deux écouteurs de départ passent : la
     * tâche inscrite auprès de SHNetwork ne rend un futur terminé qu'une fois cette écriture validée en base.
     */
    private void recordDeparture(UUID uuid, CompletableFuture<Void> saved) {
        if (network == null) return;
        CompletableFuture<Void> waiting = departureWaiters.remove(uuid);
        if (waiting != null) {
            chain(saved, waiting);
        } else {
            departureResults.put(uuid, saved);
        }
    }

    private static void chain(CompletableFuture<Void> from, CompletableFuture<Void> to) {
        from.whenComplete((ignored, error) -> {
            if (error != null) to.completeExceptionally(error);
            else to.complete(null);
        });
    }

    /**
     * Tâche de départ confiée à SHNetwork (fil principal, pendant PlayerQuitEvent ou à l'arrêt du serveur). Le futur
     * rendu ne se termine qu'une fois les pages du joueur validées en base : c'est lui qui fait attendre l'autre
     * serveur, qui ne lit les pages qu'ensuite.
     *
     * <ul>
     *   <li>Déconnexion : l'écriture est celle de {@link #unloadPlayerData} (priorité MONITOR, après les plugins qui
     *       rendent un inventaire au départ) ; on attend la sienne plutôt que de capturer trop tôt.</li>
     *   <li>Arrêt du serveur : aucune déconnexion n'a encore eu lieu, mais le plugin est encore actif. La capture et
     *       l'écriture se font ici, sans quitter le cache (l'arrêt du plugin les complète).</li>
     * </ul>
     */
    public CompletableFuture<Void> departureFuture(Player player) {
        UUID uuid = player.getUniqueId();
        CompletableFuture<Void> done = departureResults.remove(uuid);
        if (done != null) return done;
        if (quitting.contains(uuid)) {
            CompletableFuture<Void> waiting = new CompletableFuture<>();
            departureWaiters.put(uuid, waiting);
            // Notre écouteur a pu passer entre-temps
            done = departureResults.remove(uuid);
            if (done != null && departureWaiters.remove(uuid, waiting)) chain(done, waiting);
            return waiting;
        }
        PlayerInventoryData data = cache.get(uuid);
        if (data == null) return CompletableFuture.completedFuture(null);
        captureLive(player, data);
        // Objets mis de côté dans la file avant les pages : le futur de départ les couvre aussi
        asideRetry.remove(uuid);
        flushAside(Set.of(uuid));
        return submitSave(data, false, true).future();
    }

    /**
     * Copie l'inventaire porté (emplacements 0 à 35, sauf le sélecteur) dans la page courante. Si le sélecteur
     * porté indique une autre page accessible, l'inventaire a été remplacé par un plugin (restauration, parcours) :
     * c'est cette page qu'il représente désormais. Un sélecteur absent ou faux est remis. Un sélecteur trouvé
     * ailleurs est supprimé ; une pile au-delà de sa taille est corrigée dans l'inventaire lui-même et l'excédent est
     * rangé. Réparations silencieuses.
     */
    public void captureLive(Player player, PlayerInventoryData data) {
        if (data == null || player == null || !player.isOnline()) return;
        PlayerInventory inv = player.getInventory();
        Integer stamp = readPageStamp(inv.getItem(switcherSlot));
        boolean beingSwitched = switching.contains(player.getUniqueId());
        if (stamp != null && stamp != data.getCurrentPage() && !beingSwitched
            && stamp >= 1 && stamp <= data.getMaxPages() && !data.isLocked(stamp)) {
            plugin.getLogger().warning("Inventaire de " + player.getName() + " remplacé par un autre plugin : il représente la page "
                + stamp + " (page portée enregistrée : " + data.getCurrentPage() + ")");
            data.setCurrentPage(stamp);
            stamp = data.getCurrentPage();
        }
        boolean needsSwitcher = stamp == null || stamp != data.getCurrentPage();
        List<ItemStack> excess = null;
        for (int i = 0; i < PAGE_SIZE; i++) {
            if (i == switcherSlot) continue;
            ItemStack item = inv.getItem(i);
            if (item == null || item.isEmpty()) continue;
            if (isSwitcherItem(item)) {
                inv.setItem(i, null);
                continue;
            }
            int limit = SlotFiller.stackLimit(item);
            if (item.getAmount() > limit) {
                if (excess == null) excess = new ArrayList<>();
                excess.addAll(PlayerInventoryData.excessParts(item, limit));
                ItemStack trimmed = item.clone();
                trimmed.setAmount(limit);
                inv.setItem(i, trimmed);
            }
        }
        data.setPage(data.getCurrentPage(), readLive(inv));
        if (excess != null) {
            storeOrKeep(player, excess, "pile au-delà de sa taille corrigée dans l'inventaire");
            data.setPage(data.getCurrentPage(), readLive(inv));
        }
        if (needsSwitcher && !beingSwitched && !player.isDead()) updateSwitcherItem(player);
    }

    /** Copie des emplacements 0 à 35 de l'inventaire porté ; l'emplacement du sélecteur est toujours vide. */
    private ItemStack[] readLive(PlayerInventory inv) {
        ItemStack[] contents = new ItemStack[PAGE_SIZE];
        for (int i = 0; i < PAGE_SIZE; i++) {
            if (i == switcherSlot) continue;
            ItemStack item = inv.getItem(i);
            if (item != null && !item.isEmpty()) contents[i] = item.clone();
        }
        return contents;
    }

    /**
     * Écriture asynchrone des pages modifiées depuis la dernière écriture validée, copiées maintenant. Après
     * validation, leurs versions sont marquées enregistrées ; en cas d'échec elles restent à écrire. L'écriture de
     * fin de session (et celle de l'arrêt) est réessayée, puis copiée sur disque si la base reste injoignable :
     * rien de ce qui n'est qu'en mémoire ne disparaît sans trace (fichier repris automatiquement à la connexion).
     */
    public CompletableFuture<Void> saveSnapshot(PlayerInventoryData data, boolean endOfSession) {
        return submitSave(data, endOfSession, false).future();
    }

    /**
     * @param persistent écriture de dernier recours hors fin de session (pages reprises d'un fichier de secours) :
     *                   réessayée et copiée sur disque comme une fin de session
     */
    private PendingSave submitSave(PlayerInventoryData data, boolean endOfSession, boolean persistent) {
        UUID uuid = data.getUuid();
        // Une pile de plus de 99 ferait échouer l'écriture de toutes les pages du joueur
        List<ItemStack> lost = data.splitOversizedStacks(switcherSlot);
        if (!lost.isEmpty()) {
            Player online = Bukkit.getPlayer(uuid);
            if (online != null && cache.get(uuid) == data) {
                storeOrKeep(online, lost, "excédent de pile avant sauvegarde");
            } else {
                for (ItemStack item : lost) {
                    plugin.getLogger().severe("Plus de place pour un excédent de pile de " + uuid + " : "
                        + item.getAmount() + "x " + item.getType() + " (non sauvegardé)");
                }
            }
        }
        PlayerInventoryData snapshot = data.snapshot();
        snapshot.setEpoch(plugin.getDatabaseManager().sessionEpoch(uuid));
        Map<Integer, Integer> versions = snapshot.snapshotVersions();
        boolean critical = endOfSession || persistent;
        long retryMillis = shuttingDown ? 2_000L : critical ? endOfSessionRetryMillis : 0L;
        CompletableFuture<Void> raw = queueDb(uuid, () -> {
            try {
                writeWithRetry(snapshot, critical, retryMillis);
            } finally {
                if (endOfSession) plugin.getDatabaseManager().forget(uuid);
            }
            return (Void) null;
        });
        CompletableFuture<Void> future = raw.whenComplete((ignored, error) -> {
            if (error != null) {
                plugin.getLogger().log(Level.SEVERE, "Failed to save inventory pages of " + uuid, error);
                DumpRef dump = dumpFiles.remove(snapshot);
                if (dump != null && !endOfSession) {
                    // Copie écrite pendant la session (reprise de secours en échec) : retirée, comme celles reprises à
                    // la connexion, dès qu'une écriture validée couvre ses pages. Conservée jusqu'à son inscription :
                    // un arrêt juste après l'inscrit quand même
                    unregisteredDumps.add(new DumpRegistration(uuid, new PendingDump(dump, versions)));
                    runOnMainThread(this::registerDumps);
                }
            } else if (!versions.isEmpty()) {
                // Conservée jusqu'à son traitement : un arrêt juste après la validation la traite quand même
                Commit commit = new Commit(data, versions);
                unprocessedCommits.add(commit);
                runOnMainThread(() -> processCommit(commit));
            }
        });
        // Suivi sur le futur final : quand l'arrêt le voit terminé, la validation (ou le fichier de secours) est déjà
        // inscrite, jamais encore en cours sur le thread de la base
        PendingSave tracked = new PendingSave(data, snapshot, future);
        if (critical) {
            inFlightCritical.add(tracked);
            future.whenComplete((ignored, error) -> inFlightCritical.remove(tracked));
        }
        return tracked;
    }

    /** Thread principal (ou arrêt) : inscrit les fichiers de secours écrits pendant une session, dans leur ordre. */
    private void registerDumps() {
        DumpRegistration registration;
        while ((registration = unregisteredDumps.poll()) != null) {
            pendingDumps.computeIfAbsent(registration.uuid(), k -> new ArrayList<>()).add(registration.dump());
        }
    }

    private void processCommit(Commit commit) {
        if (unprocessedCommits.remove(commit)) onSaveCommitted(commit.data(), commit.versions());
    }

    /**
     * Thread principal, après une écriture validée (fin de session comprise) : versions marquées enregistrées, et
     * fichiers de secours retirés dès qu'une écriture validée couvre toutes les pages qu'ils ont restaurées.
     */
    private void onSaveCommitted(PlayerInventoryData data, Map<Integer, Integer> versions) {
        data.markSaved(versions);
        List<PendingDump> dumps = pendingDumps.get(data.getUuid());
        if (dumps == null) return;
        dumps.removeIf(dump -> {
            for (Map.Entry<Integer, Integer> page : dump.versions().entrySet()) {
                if (!data.isSavedAtLeast(page.getKey(), page.getValue())) return false;
            }
            retire(dump.ref(), ".applied", data.getUuid());
            return true;
        });
        if (dumps.isEmpty()) pendingDumps.remove(data.getUuid());
    }

    /** Thread de la base. Les pauses s'interrompent dès l'arrêt du plugin : la copie part alors sur disque. */
    private void writeWithRetry(PlayerInventoryData snapshot, boolean critical, long retryMillis) throws Exception {
        long deadline = System.currentTimeMillis() + retryMillis;
        long pause = 1_000L;
        while (true) {
            try {
                plugin.getDatabaseManager().save(snapshot);
                return;
            } catch (SessionSupersededException e) {
                // Un autre serveur a repris le joueur depuis ce chargement : réessayer écraserait ses pages plus récentes.
                // La copie est gardée à part, jamais reprise toute seule.
                if (critical) writeUnsavedFile(snapshot, e);
                throw e;
            } catch (Exception e) {
                boolean outOfTime = System.currentTimeMillis() + pause > deadline;
                if (outOfTime || shuttingDown) {
                    // Seule la dernière écriture d'un joueur est copiée sur disque (fin de session, ou copie finale de
                    // l'arrêt écrite par shutdown) : une écriture plus ancienne, dépassée, ne doit jamais revenir
                    if (critical) writeUnsavedFile(snapshot, e);
                    throw e;
                }
                plugin.getLogger().warning("Écriture des pages de " + snapshot.getUuid() + " échouée ("
                    + e.getMessage() + "), nouvel essai dans " + pause / 1000 + " s");
                // Réveil immédiat à l'arrêt du plugin : la boucle copie alors sur disque au lieu d'attendre
                shutdownSignal.await(pause, TimeUnit.MILLISECONDS);
                pause = Math.min(pause * 2, 30_000L);
            }
        }
    }

    private static File unsavedFolder(SHInventoryPages plugin) {
        return new File(plugin.getDataFolder(), "unsaved");
    }

    /**
     * Dernier recours : les pages qui n'ont pas pu être écrites sont gardées. En mode réseau elles vont d'abord en
     * base (table shinventorypages_unsaved), lisible par tous les serveurs ; sur un serveur seul, ou si la base ne
     * répond pas, sur disque. Elles sont reprises automatiquement à la prochaine connexion du joueur
     * ({@link #applyUnsaved}), ou par /shinventorypages recover pour un fichier. Une écriture refusée parce qu'un autre serveur a
     * repris le joueur est gardée dans un fichier « .superseded », jamais reprise toute seule.
     */
    private void writeUnsavedFile(PlayerInventoryData snapshot, Exception cause) {
        if (snapshot.pagesView().isEmpty() || !dumped.add(snapshot)) return;
        boolean superseded = cause instanceof SessionSupersededException;
        try {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.set("uuid", snapshot.getUuid().toString());
            yaml.set("current_page", snapshot.getCurrentPage());
            // Version de session qui a produit ces pages : une session plus récente d'un autre serveur les dépasse
            if (snapshot.getEpoch() >= 0) yaml.set("epoch", snapshot.getEpoch());
            for (Map.Entry<Integer, ItemStack[]> page : snapshot.pagesView().entrySet()) {
                yaml.set("pages." + page.getKey(), ItemCodec.encodePage(page.getValue(), plugin.getLogger()));
            }
            // Marque de fin et écriture atomique : un fichier coupé par un arrêt brutal n'est jamais pris pour vide
            yaml.set("complete", true);
            if (network != null && !superseded) {
                try {
                    long id = plugin.getDatabaseManager().storeDump(snapshot.getUuid(), snapshot.getEpoch(), yaml.saveToString());
                    dumpFiles.put(snapshot, DumpRef.row(id));
                    plugin.getLogger().log(Level.SEVERE, "Écriture des pages de " + snapshot.getUuid() + " échouée : copie de secours gardée en base"
                        + " (ligne " + id + " de shinventorypages_unsaved), reprise à sa prochaine connexion sur n'importe quel serveur", cause);
                    return;
                } catch (Exception e) {
                    plugin.getLogger().log(Level.WARNING, "Copie de secours impossible en base, copie sur disque : " + e.getMessage());
                }
            }
            File folder = unsavedFolder(plugin);
            if (!folder.isDirectory() && !folder.mkdirs()) throw new IllegalStateException("cannot create " + folder);
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS").format(new Date());
            File file = new File(folder, snapshot.getUuid() + "-" + stamp + (superseded ? ".superseded" : ".yml"));
            File temp = new File(folder, file.getName() + ".tmp");
            yaml.save(temp);
            java.nio.file.Files.move(temp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            dumpFiles.put(snapshot, DumpRef.of(file));
            if (superseded) {
                plugin.getLogger().log(Level.SEVERE, "Pages de " + snapshot.getUuid() + " dépassées par un autre serveur (le joueur y a été"
                    + " repris avant la fin de cette écriture) : gardées dans " + file.getPath() + ", à examiner (/shinventorypages recover <fichier> force)", cause);
            } else {
                plugin.getLogger().log(Level.SEVERE, "Base injoignable : pages de " + snapshot.getUuid()
                    + " gardées dans " + file.getPath() + " (reprises à la prochaine connexion)", cause);
            }
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "PERTE : pages de " + snapshot.getUuid()
                + " ni écrites en base ni sur disque", e);
        }
    }

    /**
     * Connexion : une copie de secours de ce joueur contient des pages plus récentes que la base (écriture échouée
     * à son dernier départ). Lecture stricte et tout ou rien : une copie incomplète ou dont une page est illisible
     * est mise de côté (« .failed ») sans rien appliquer. Sinon ses pages remplacent celles de la base ; la page
     * courante de la copie est ignorée (l'inventaire porté enregistré par Minecraft fait foi). La copie n'est retirée
     * (« .applied », ou ligne supprimée) qu'une fois ses pages couvertes par une écriture validée (onSaveCommitted) :
     * un arrêt avant ne perd rien.
     *
     * <p>En mode réseau, une copie qui porte une version de session n'est reprise que si elle vient de la session
     * précédente : celle d'une session que l'autre serveur a dépassée depuis aurait écrasé des pages plus récentes
     * (mise de côté sous « .superseded »). Elles viennent des fichiers de ce serveur et des lignes de la base.</p>
     *
     * @return les copies appliquées
     */
    private List<DumpRef> applyUnsaved(Player player, PlayerInventoryData data, NetworkLoad load) {
        UUID uuid = player.getUniqueId();
        List<DumpRef> applied = new ArrayList<>();
        pendingDumps.remove(uuid);
        File[] files = unsavedFolder(plugin).listFiles((dir, name) -> name.startsWith(uuid + "-") && name.endsWith(".yml"));
        if (files != null) {
            java.util.Arrays.sort(files, java.util.Comparator.comparing(File::getName));
            for (File file : files) {
                DumpRef ref = DumpRef.of(file);
                YamlConfiguration yaml;
                try {
                    yaml = new YamlConfiguration();
                    yaml.load(file);
                } catch (Exception e) {
                    plugin.getLogger().log(Level.SEVERE, "Fichier de secours illisible, mis de côté sans rien appliquer : " + file.getPath(), e);
                    retire(ref, ".failed", uuid);
                    continue;
                }
                applyDump(player, data, ref, yaml, load, applied);
            }
        }
        if (load != null) {
            for (NetworkDump dump : load.dumps()) {
                DumpRef ref = DumpRef.row(dump.id());
                YamlConfiguration yaml = new YamlConfiguration();
                try {
                    yaml.loadFromString(dump.yaml());
                } catch (Exception e) {
                    plugin.getLogger().log(Level.SEVERE, "Copie de secours illisible en base, laissée telle quelle : " + ref.describe(), e);
                    continue;
                }
                applyDump(player, data, ref, yaml, load, applied);
            }
        }
        return applied;
    }

    private void applyDump(Player player, PlayerInventoryData data, DumpRef ref, YamlConfiguration yaml, NetworkLoad load, List<DumpRef> applied) {
        UUID uuid = player.getUniqueId();
        Map<Integer, ItemStack[]> decoded;
        try {
            decoded = decodeDump(yaml, true);
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Copie de secours illisible, mise de côté sans rien appliquer : " + ref.describe(), e);
            if (!ref.isRow()) retire(ref, ".failed", uuid);
            return;
        }
        long epoch = yaml.getLong("epoch", -1L);
        if (load != null && epoch > 0 && epoch != load.prior()) {
            plugin.getLogger().severe("Copie de secours " + ref.describe() + " de " + player.getName() + " dépassée par un autre serveur"
                + " (session " + epoch + ", précédente " + load.prior() + ") : non reprise");
            if (!ref.isRow()) retire(ref, ".superseded", uuid);
            return;
        }
        decoded.forEach(data::replaceStoredPage);
        Map<Integer, Integer> restoredVersions = new HashMap<>();
        for (Integer page : decoded.keySet()) restoredVersions.put(page, data.versionOf(page));
        pendingDumps.computeIfAbsent(uuid, k -> new ArrayList<>()).add(new PendingDump(ref, restoredVersions));
        applied.add(ref);
        plugin.getLogger().warning(decoded.size() + " page(s) de " + player.getName()
            + " reprises de la copie de secours " + ref.describe());
    }

    /** Pages d'une copie de secours complète, sans sa page courante si {@code skipWornPage}. */
    private static Map<Integer, ItemStack[]> decodeDump(YamlConfiguration yaml, boolean skipWornPage) throws Exception {
        if (!yaml.getBoolean("complete", false)) throw new java.io.IOException("copie incomplète");
        int filePage = yaml.getInt("current_page", -1);
        Map<Integer, ItemStack[]> pages = new java.util.TreeMap<>();
        var section = yaml.getConfigurationSection("pages");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                int page = Integer.parseInt(key);
                if (skipWornPage && page == filePage) continue;
                pages.put(page, ItemCodec.decodePage(section.getString(key), PAGE_SIZE));
            }
        }
        return pages;
    }

    private static Map<Integer, ItemStack[]> readUnsavedFile(File file, boolean skipWornPage) throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(file);
        return decodeDump(yaml, skipWornPage);
    }

    /**
     * Retire une copie de secours traitée : un fichier est renommé (à défaut supprimé, jamais repris deux fois), une
     * ligne de la base est supprimée (hors du thread principal, dans la file du joueur).
     */
    private void retire(DumpRef ref, String suffix, UUID uuid) {
        if (ref.isRow()) {
            queueDb(uuid, () -> {
                plugin.getDatabaseManager().deleteDump(ref.rowId());
                return null;
            }).whenComplete((ignored, error) -> {
                if (error != null) {
                    plugin.getLogger().log(Level.SEVERE, "Copie de secours " + ref.describe() + " non supprimée : elle serait reprise à"
                        + " la prochaine connexion, à supprimer à la main", error);
                }
            });
            return;
        }
        File file = ref.file();
        if (file.renameTo(new File(file.getPath() + suffix))) return;
        if (!file.delete()) {
            plugin.getLogger().severe("Fichier de secours ni renommé ni supprimé, à retirer à la main : " + file.getPath());
        }
    }

    /**
     * /shinventorypages recover : réécrit en base les pages d'un fichier de secours, pour un joueur hors ligne qui ne s'est pas
     * reconnecté depuis (sinon la base est plus récente : refus, sauf « force »). La page courante du fichier n'est
     * pas écrite : elle vit dans l'inventaire enregistré par Minecraft ; la page courante en base devient celle du
     * fichier, celle que représente cet inventaire. En mode réseau, un fichier d'une session dépassée par un autre
     * serveur est refusé de même, sauf « force ».
     */
    public void recoverUnsaved(CommandSender sender, String fileName, boolean force) {
        File file = new File(unsavedFolder(plugin), fileName);
        if (!file.isFile() || fileName.contains("/") || fileName.contains("\\")) {
            MessageUtil.sendMessage(sender, config.getMessage("recover_not_found", "%file%", fileName));
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        UUID uuid;
        try {
            uuid = UUID.fromString(String.valueOf(yaml.getString("uuid")));
        } catch (IllegalArgumentException e) {
            MessageUtil.sendMessage(sender, config.getMessage("recover_not_found", "%file%", fileName));
            return;
        }
        if (Bukkit.getPlayer(uuid) != null || cache.containsKey(uuid) || loadTokens.containsKey(uuid)) {
            MessageUtil.sendMessage(sender, config.getMessage("recover_player_online"));
            return;
        }
        if (!force && Bukkit.getOfflinePlayer(uuid).getLastLogin() > file.lastModified()) {
            MessageUtil.sendMessage(sender, config.getMessage("recover_stale", "%file%", fileName));
            return;
        }
        int maxPossible = config.getMaxPossiblePages();
        queueDb(uuid, () -> {
            // État de la base relu d'abord : seules les pages du fichier sont écrites, sauf sa page courante, et la page
            // courante en base devient celle du fichier (celle que représente l'inventaire enregistré par Minecraft)
            DatabaseManager db = plugin.getDatabaseManager();
            PlayerInventoryData stored = db.load(uuid, maxPossible);
            NetworkLoad claim = db.takeNetworkLoad(uuid);
            long fileEpoch = yaml.getLong("epoch", -1L);
            if (!force && claim != null && fileEpoch > 0 && fileEpoch != claim.prior()) {
                db.forget(uuid);
                throw new SupersededDumpException("session " + fileEpoch + " dépassée (précédente : " + claim.prior() + ")");
            }
            PlayerInventoryData data = stored != null ? stored : new PlayerInventoryData(uuid, maxPossible);
            // La page courante du fichier est celle que l'inventaire porté (fichier joueur) représente : elle seule
            // est sautée ; la page courante enregistrée en base peut être périmée et ne protège rien
            data.setLoadedCurrentPage(yaml.getInt("current_page", data.getCurrentPage()));
            readUnsavedFile(file, true).forEach(data::replaceStoredPage);
            PlayerInventoryData snapshot = data.snapshot();
            snapshot.setEpoch(db.sessionEpoch(uuid));
            db.save(snapshot);
            db.forget(uuid);
            return null;
        }).whenComplete((ignored, error) -> runOnMainThread(() -> {
            if (error == null) {
                retire(DumpRef.of(file), ".recovered", uuid);
                MessageUtil.sendMessage(sender, config.getMessage("recover_done", "%file%", fileName));
            } else if (error instanceof SupersededDumpException || error.getCause() instanceof SupersededDumpException) {
                MessageUtil.sendMessage(sender, config.getMessage("recover_superseded", "%file%", fileName));
            } else {
                plugin.getLogger().log(Level.SEVERE, "Réimport de " + fileName + " échoué", error);
                MessageUtil.sendMessage(sender, config.getMessage("recover_failed", "%file%", fileName));
            }
        }));
    }

    private void runOnMainThread(Runnable task) {
        if (!plugin.isEnabled()) return;
        if (Bukkit.isPrimaryThread()) {
            task.run();
            return;
        }
        try {
            Bukkit.getScheduler().runTask(plugin, task);
        } catch (RuntimeException ignored) {
            // Plugin désactivé entre-temps : la sauvegarde finale a tout écrit
        }
    }

    /** Enregistrement Minecraft de l'inventaire porté et du sélecteur, aligné sur l'écriture des pages. */
    private void savePlayerFile(Player player) {
        if (!savePlayerFileOnSwitch) return;
        try {
            player.saveData();
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, "Could not save player file of " + player.getName(), e);
        }
    }

    /**
     * Sauvegarde regroupée : au plus une écriture par joueur sur le délai configuré (un joueur à l'inventaire plein
     * qui mine déclencherait sinon une écriture par objet rangé). L'inventaire porté est capturé juste avant.
     */
    public void scheduleDeferredSave(UUID uuid) {
        // Arrêt en cours : la sauvegarde finale capture et écrit déjà tout
        if (!plugin.isEnabled() || !deferredSaves.add(uuid)) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!deferredSaves.remove(uuid)) return;
            PlayerInventoryData data = cache.get(uuid);
            if (data == null) return;
            Player player = Bukkit.getPlayer(uuid);
            if (player != null) captureLive(player, data);
            saveSnapshot(data, false);
        }, Math.max(1L, deferredSaveTicks));
    }

    /** Capture et sauvegarde de tous les joueurs chargés, étalées sur une seconde. */
    public void autoSaveAll() {
        int index = 0;
        for (UUID uuid : new ArrayList<>(cache.keySet())) {
            long delay = index++ % 20;
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                PlayerInventoryData data = cache.get(uuid);
                if (data == null) return;
                Player player = Bukkit.getPlayer(uuid);
                if (player != null) captureLive(player, data);
                saveSnapshot(data, false);
            }, delay);
        }
    }

    /** Capture et sauvegarde immédiates de tous les joueurs chargés. */
    public CompletableFuture<Void> saveAllNow() {
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (PendingSave pending : submitAll()) futures.add(pending.future());
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }

    private List<PendingSave> submitAll() {
        List<PendingSave> pending = new ArrayList<>();
        for (Map.Entry<UUID, PlayerInventoryData> entry : cache.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player != null) captureLive(player, entry.getValue());
            if (shuttingDown && player != null) recordHistory(player, entry.getValue(), PageHistory.Reason.QUIT);
            pending.add(submitSave(entry.getValue(), false, false));
        }
        return pending;
    }

    /**
     * Arrêt du serveur ou du plugin : tout est capturé et soumis ; les nouveaux essais en attente cessent. Ce qui
     * n'est pas validé en base dans le délai est copié sur disque depuis ce thread, avant que le serveur ne s'arrête.
     */
    public void shutdown(long timeoutSeconds) {
        shuttingDown = true;
        shutdownSignal.countDown();
        deferredSaves.clear();
        alignedPending.clear();
        List<PendingSave> pending = submitAll();
        // Fins de session encore en file (joueurs partis juste avant l'arrêt) : attendues et copiées de même
        pending.addAll(inFlightCritical);
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
        int dumpedCount = 0;
        for (PendingSave save : pending) {
            long left = Math.max(0, deadline - System.currentTimeMillis());
            try {
                save.future().get(left, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                writeUnsavedFile(save.snapshot(), e);
                dumpedCount++;
            }
        }
        // Objets mis de côté : dernières versions dans la file, attendues au moins quelques secondes même si les pages ont
        // pris tout le délai ; une liste dont la dernière version n'est pas confirmée en base part sur disque (une
        // écriture qui la couvre et finit plus tard retire la copie)
        asideRetry.clear();
        flushAside(null);
        long asideDeadline = Math.max(deadline, System.currentTimeMillis() + 5000L);
        for (CompletableFuture<Void> write : new ArrayList<>(asideWrites.values())) {
            try {
                write.get(Math.max(0, asideDeadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                // Déjà dans la console ; la liste part sur disque juste après
            }
        }
        for (AsideItems.Pending unwritten : aside.unconfirmed()) writeAsideFile(unwritten, false);
        // Le plugin est arrêté (plus de tâche planifiée) : toutes les validations restantes sont traitées ici, celles
        // de l'arrêt comme celles arrivées juste avant, fichiers de secours couverts compris
        registerDumps();
        for (Commit commit : new ArrayList<>(unprocessedCommits)) processCommit(commit);
        if (dumpedCount == 0) {
            plugin.getLogger().info("All inventory pages saved.");
        } else {
            plugin.getLogger().severe(dumpedCount + " joueur(s) : pages non écrites en base à l'arrêt, gardées dans unsaved/");
        }
    }

    /**
     * Ajoute une opération en base à la file du joueur : elle démarre quand la précédente est terminée (même en
     * échec), sur l'exécuteur de la base.
     */
    private <T> CompletableFuture<T> queueDb(UUID uuid, Callable<T> operation) {
        CompletableFuture<T> result = new CompletableFuture<>();
        CompletableFuture<?> tail = dbQueues.compute(uuid, (key, previous) -> {
            CompletableFuture<?> start = previous != null ? previous : CompletableFuture.completedFuture(null);
            return start.handle((ignored, error) -> null)
                .thenRunAsync(() -> {
                    try {
                        result.complete(operation.call());
                    } catch (Throwable t) {
                        result.completeExceptionally(t);
                    }
                }, runnable -> {
                    try {
                        dbExecutor.execute(runnable);
                    } catch (java.util.concurrent.RejectedExecutionException rejected) {
                        // Exécuteur déjà arrêté : l'opération passe sur ce thread plutôt que de ne jamais s'exécuter
                        runnable.run();
                    }
                })
                .whenComplete((ignored, error) -> {
                    if (error != null) result.completeExceptionally(error);
                });
        });
        tail.whenComplete((ignored, error) -> dbQueues.remove(uuid, tail));
        return result;
    }

    // =========================================================================
    //  CHANGEMENT DE PAGE
    // =========================================================================

    /** Page suivante ou précédente, dans l'ordre du sélecteur. */
    public void switchPage(Player player, boolean next) {
        switchPage(player, data -> data.nextAccessiblePage(data.getCurrentPage(), next));
    }

    /**
     * Porte directement la page {@code page} (menu des pages, touche numérique sur le sélecteur, /pages).
     *
     * @return vrai si le joueur porte maintenant cette page
     */
    public boolean switchToPage(Player player, int page) {
        return switchPage(player, data -> data.isAccessible(page) ? page : -1);
    }

    /** Vrai si le joueur a changé de page ; {@code targetOf} rend la page voulue, lue après la capture de l'inventaire. */
    private boolean switchPage(Player player, ToIntFunction<PlayerInventoryData> targetOf) {
        UUID uuid = player.getUniqueId();
        PlayerInventoryData data = cache.get(uuid);
        if (data == null) {
            MessageUtil.sendMessage(player, config.getMessage("data_loading"));
            updateSwitcherItem(player);
            return false;
        }
        if (switching.contains(uuid)) return false;
        if (!pagesOpen(player)) {
            playSound(player, failSound);
            MessageUtil.sendMessage(player, config.getMessage("cant_switch_here"));
            updateSwitcherItem(player);
            return false;
        }
        int now = Bukkit.getCurrentTick();
        Integer last = lastSwitchTick.get(uuid);
        if (last != null && now - last < switchCooldownTicks) return false;

        // Capture d'abord : une restauration d'inventaire par un autre plugin change la page portée
        int before = data.getCurrentPage();
        captureLive(player, data);
        if (data.getCurrentPage() != before) {
            updateSwitcherItem(player);
            return false;
        }
        int current = data.getCurrentPage();
        int target = targetOf.applyAsInt(data);
        if (target < 0 || target == current) {
            updateSwitcherItem(player);
            return false;
        }
        lastSwitchTick.put(uuid, now);

        PlayerPageSwitchEvent event = new PlayerPageSwitchEvent(player, current, target, false);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled() || cache.get(uuid) != data || data.getCurrentPage() != current || !player.isOnline()) {
            updateSwitcherItem(player);
            return false;
        }

        List<ItemStack> leftovers;
        switching.add(uuid);
        try {
            // Un écouteur a pu toucher l'inventaire : dernière capture sous verrou, sans effet de bord
            data.setPage(current, readLive(player.getInventory()));
            leftovers = data.splitOversizedStacks(switcherSlot);
            data.setCurrentPage(target);
            leftovers.addAll(applyCurrentPage(player, data));
            updateSwitcherItem(player);
        } finally {
            switching.remove(uuid);
        }
        storeOrKeep(player, leftovers, "objets déplacés au changement de page");
        // Base et fichier du joueur écrits ensemble, tout de suite (au plus une fois par seconde, le reste regroupé) :
        // un arrêt brutal, ou un enregistrement du fichier joueur par le serveur juste après, ne peut plus opposer
        // une page déjà écrite en base à un inventaire porté d'un autre moment (objet présent deux fois)
        if (!saveOnPageSwitch) {
            scheduleDeferredSave(uuid);
        } else if (data.changedSinceAligned(current) || alignedPending.contains(uuid)
            || !data.isSavedAtLeast(current, data.versionOf(current))) {
            // Rien n'a pu passer d'une page à l'autre si la page quittée n'a pas changé depuis le dernier alignement et
            // que celui-ci est validé en base : simple feuilletage, rien à écrire
            alignedSave(player, data);
        }
        playSound(player, switchSound);
        return true;
    }

    /** Vrai si le joueur peut changer de page ici et maintenant (pages chargées, ni monde interdit ni blocage). */
    public boolean canSwitchPages(Player player) {
        return cache.containsKey(player.getUniqueId()) && pagesOpen(player);
    }

    public void playFailSound(Player player) {
        playSound(player, failSound);
    }

    /**
     * Écrit la page courante des données dans l'inventaire porté. Un objet enregistré sur l'index du sélecteur
     * (emplacement changé par un /shinventorypages reload) ne peut pas y être posé : il est rendu pour être rangé ailleurs.
     */
    private List<ItemStack> applyCurrentPage(Player player, PlayerInventoryData data) {
        int number = data.getCurrentPage();
        ItemStack[] contents = data.page(number);
        List<ItemStack> displaced = new ArrayList<>();
        ItemStack reserved = contents[switcherSlot];
        if (reserved != null) {
            data.clearSlot(number, switcherSlot);
            if (!reserved.isEmpty() && !isSwitcherItem(reserved)) displaced.add(reserved);
        }
        PlayerInventory inv = player.getInventory();
        for (int i = 0; i < PAGE_SIZE; i++) {
            if (i == switcherSlot) continue;
            ItemStack item = contents[i];
            inv.setItem(i, item != null && !item.isEmpty() ? item.clone() : null);
        }
        return displaced;
    }

    /**
     * Les pages enregistrées sont figées quand le changement de page l'est (monde interdit, parcours...) : un kit
     * d'arène ou de parcours ne doit jamais pouvoir s'y glisser, ni en sortir.
     */
    private boolean pagesOpen(Player player) {
        return !isBlacklistedWorld(player.getWorld().getName()) && !apiBlocked(player);
    }

    private boolean apiBlocked(Player player) {
        Set<String> blocks = apiBlocks.get(player.getUniqueId());
        return blocks != null && !blocks.isEmpty();
    }

    // =========================================================================
    //  RANGEMENT DES OBJETS : inventaire porté puis pages suivantes
    // =========================================================================

    /** Copie des emplacements 0 à 35 de l'inventaire porté, sélecteur compris (il ne se fond avec rien). */
    private static ItemStack[] liveSlots(PlayerInventory inv) {
        // Copie du tableau seulement : SlotFiller ne modifie jamais une pile, il en pose une nouvelle
        return inv.getStorageContents();
    }

    /** Réservations encore valides d'un joueur, ou null. */
    private Deque<Reservation> activeReservations(UUID uuid) {
        Deque<Reservation> pending = reservations.get(uuid);
        if (pending == null) return null;
        int now = Bukkit.getCurrentTick();
        for (Reservation reservation : pending) {
            reservation.parts.removeIf(part -> part[0] <= 0 || now - part[1] > reservationTicks);
        }
        pending.removeIf(reservation -> reservation.parts.isEmpty());
        if (pending.isEmpty()) {
            reservations.remove(uuid);
            return null;
        }
        return pending;
    }

    /**
     * Réserve la place d'objets laissés au ramassage. Regroupée par objet, mais chaque part garde son heure : un flux
     * d'objets jamais ramassés (eau, entonnoir, ramassage interdit) ne réserve que ses dernières secondes.
     */
    private void reserve(UUID uuid, ItemStack stack, int amount) {
        int now = Bukkit.getCurrentTick();
        Deque<Reservation> pending = reservations.computeIfAbsent(uuid, k -> new ArrayDeque<>());
        Reservation target = null;
        for (Reservation reservation : pending) {
            if (reservation.item.isSimilar(stack)) {
                target = reservation;
                break;
            }
        }
        if (target == null) {
            if (pending.size() >= MAX_RESERVATION_ITEMS) pending.pollFirst();
            target = new Reservation(stack.clone());
            pending.addLast(target);
        }
        int[] last = target.parts.peekLast();
        if (last != null && last[1] == now) {
            last[0] += amount;
            return;
        }
        // Une part par tick au plus : le plafond couvre toute la fenêtre, aucune part n'est oubliée avant d'expirer
        if (target.parts.size() > reservationTicks + 1) target.parts.pollFirst();
        target.parts.addLast(new int[]{amount, now});
    }

    /**
     * Place que l'inventaire porté offre encore à {@code template}, comme le ramassage vanilla la verrait (main
     * secondaire comprise), moins celle des objets déjà laissés au ramassage et pas encore ramassés.
     */
    private int liveRoom(Player player, ItemStack template) {
        PlayerInventory inv = player.getInventory();
        Deque<Reservation> pending = activeReservations(player.getUniqueId());
        if (pending == null) {
            return SlotFiller.capacity(inv.getStorageContents(), template, switcherSlot) + offHandRoom(inv, template);
        }
        ItemStack[] virtual = liveSlots(inv);
        for (Reservation reservation : pending) {
            SlotFiller.fill(virtual, reservation.item, reservation.total(), switcherSlot, null);
        }
        // Avec des réservations en cours, la main secondaire n'est pas comptée : prudence
        return SlotFiller.capacity(virtual, template, switcherSlot);
    }

    private static int offHandRoom(PlayerInventory inv, ItemStack template) {
        ItemStack offHand = inv.getItemInOffHand();
        if (offHand.isEmpty() || !offHand.isSimilar(template)) return 0;
        return Math.max(0, SlotFiller.stackLimit(offHand) - offHand.getAmount());
    }

    private static int fillOffHand(PlayerInventory inv, ItemStack template, int amount) {
        int room = offHandRoom(inv, template);
        int put = Math.min(room, amount);
        if (put <= 0) return 0;
        ItemStack grown = inv.getItemInOffHand().clone();
        grown.setAmount(grown.getAmount() + put);
        inv.setItemInOffHand(grown);
        return put;
    }

    /**
     * Range {@code amount} exemplaires de {@code template} : piles partielles puis emplacements libres de
     * l'inventaire porté (au plus {@code liveBudget}, et jamais la place réservée au ramassage), main secondaire si
     * elle porte une pile compatible, puis piles partielles et emplacements libres des autres pages par numéro
     * croissant. Jamais sur l'emplacement du sélecteur, jamais pendant un changement de page, jamais dans des pages
     * figées.
     */
    private Placement place(Player player, ItemStack template, int amount, int liveBudget) {
        if (amount <= 0 || switching.contains(player.getUniqueId())) return Placement.NONE;
        int live = 0;
        int room = liveBudget <= 0 ? 0 : Math.min(liveBudget, liveRoom(player, template));
        if (room > 0) {
            PlayerInventory inv = player.getInventory();
            int toLive = Math.min(amount, room);
            ItemStack[] slots = liveSlots(inv);
            boolean[] changed = new boolean[PAGE_SIZE];
            live = SlotFiller.fill(slots, template, toLive, switcherSlot, changed);
            for (int i = 0; i < PAGE_SIZE; i++) {
                if (changed[i]) inv.setItem(i, slots[i]);
            }
            if (live < toLive) live += fillOffHand(inv, template, toLive - live);
        }
        int stored = 0;
        int firstPage = -1;
        PlayerInventoryData data = cache.get(player.getUniqueId());
        if (amount > live && data != null && pagesOpen(player)) {
            PlayerInventoryData.StoredFill fill = data.fillStoredPages(template, amount - live, switcherSlot);
            stored = fill.placed();
            firstPage = fill.firstPage();
            if (stored > 0) {
                scheduleDeferredSave(player.getUniqueId());
                ItemStack one = template.clone();
                one.setAmount(1);
                Bukkit.getPluginManager().callEvent(new PlayerItemsStoredEvent(player, one, stored, firstPage));
            }
        }
        return new Placement(live, stored, firstPage);
    }

    /**
     * Range des objets rendus par le plugin lui-même ; ce qui ne trouve aucune place est mis de côté, et ne tombe aux
     * pieds du joueur que si sa liste d'objets mis de côté est pleine ou illisible.
     */
    private void storeOrKeep(Player player, Collection<ItemStack> items, String reason) {
        if (items.isEmpty()) return;
        int total = 0;
        int kept = 0;
        int dropped = 0;
        for (ItemStack item : items) {
            if (item == null || item.isEmpty()) continue;
            total += item.getAmount();
            Placement placement = place(player, item, item.getAmount(), Integer.MAX_VALUE);
            int left = item.getAmount() - placement.total();
            if (left > 0) {
                int aside = keepAside(player, item, left);
                kept += aside;
                left -= aside;
            }
            if (left > 0) {
                ItemStack rest = item.clone();
                rest.setAmount(left);
                player.getWorld().dropItemNaturally(player.getLocation(), rest);
                dropped += left;
            }
        }
        if (total > 0) {
            plugin.getLogger().warning(reason + " (" + player.getName() + ") : " + total + " objet(s) rangé(s)"
                + (kept > 0 ? ", dont " + kept + " mis de côté" : "")
                + (dropped > 0 ? ", dont " + dropped + " posé(s) au sol faute de place" : ""));
        }
    }

    /** Joueur qui peut recevoir le débordement d'un objet apparu près de lui. */
    public boolean isEligibleRecipient(Player player, World world) {
        return player != null
            && player.isOnline()
            && !player.isDead()
            && player.getWorld() == world
            && player.getGameMode() != GameMode.SPECTATOR
            && player.getCanPickupItems()
            && cache.containsKey(player.getUniqueId())
            && !switching.contains(player.getUniqueId())
            && pagesOpen(player);
    }

    /** Objet marqué par le plugin qui le fait apparaître (décor, empileur à quantité cachée) : jamais rangé. */
    public boolean isForeign(Item entity) {
        return entity.getThrower() != null
            || !entity.canPlayerPickup()
            || entity.getPickupDelay() >= NEVER_PICKUP_DELAY
            || !entity.canMobPickup()
            || entity.customName() != null;
    }

    /**
     * Objet apparu sur un joueur ({@link org.Cry_Legende.sHInventoryPages.listeners.OverflowListener}), pendant son
     * ItemSpawnEvent en priorité HIGH. S'il tient dans l'inventaire porté, une fois réservée la place des objets
     * déjà laissés au ramassage, il reste au ramassage vanilla. Sinon il est rangé (inventaire porté puis pages) :
     * l'apparition est annulée s'il est rangé en entier, sinon sa pile est réduite au reste. Tout se décide ici,
     * avant WildStacker (HIGHEST) : l'empileur ne lit la quantité qu'après, et n'empile que le reste. Décider plus
     * tard (fin de tick) dupliquait : WildStacker avait déjà fusionné les piles dans sa propre réserve.
     */
    public void captureSpawnedItem(Player player, ItemSpawnEvent event, java.util.function.Supplier<String> giver) {
        Item entity = event.getEntity();
        ItemStack stack = entity.getItemStack();
        int amount = stack.getAmount();
        if (amount <= 0) return;
        int room = liveRoom(player, stack);
        if (room >= amount) {
            reserve(player.getUniqueId(), stack, amount);
            return;
        }
        // Vérification la plus coûteuse (pile d'appels) seulement quand il faut vraiment ranger
        String from = null;
        if (giver != null) {
            from = giver.get();
            if (from == null) return;
        }
        // Adressé au joueur : propriétaire fixé (/give, objet rendu par un plugin), ou posé à ses pieds par un plugin
        // de overflow.set_aside.plugins. Le reste d'un don adressé est mis de côté plutôt que laissé au sol.
        boolean addressed = player.getUniqueId().equals(entity.getOwner())
            || (from != null && asidePlugins.contains(from.toLowerCase(java.util.Locale.ROOT)));
        Placement placement = place(player, stack, amount, room);
        int left = amount - placement.total();
        int kept = left > 0 && addressed ? keepAside(player, stack, left) : 0;
        left -= kept;
        if (placement.total() > 0 || kept > 0) {
            if (left == 0) {
                event.setCancelled(true);
            } else {
                ItemStack rest = stack.clone();
                rest.setAmount(left);
                entity.setItemStack(rest);
            }
            if (placement.total() > 0) playSound(player, overflowSound, overflowVolume, overflowPitch);
        }
        if (placement.stored() > 0) notices.stored(player, placement.stored(), placement.firstPage());
        PlayerInventoryData data = cache.get(player.getUniqueId());
        if (left > 0 && data != null && data.getMaxPages() > 1) notices.full(player);
    }

    // =========================================================================
    //  OBJETS MIS DE CÔTÉ : dons sans place, livrés dès qu'une place se libère
    // =========================================================================

    /** Piles essayées au plus par joueur à chaque livraison : une longue liste ne pèse jamais sur un seul tick. */
    private static final int ASIDE_STACKS_PER_DELIVERY = 64;
    /** Piles incomplètes du joueur retenues pour trouver les objets mis de côté qui peuvent les compléter. */
    private static final int ASIDE_PARTIAL_TEMPLATES = 36;

    /** Joueurs dont la liste pleine est déjà signalée dans la console (jusqu'à leur prochaine livraison). */
    private final Set<UUID> asideFullWarned = ConcurrentHashMap.newKeySet();
    /**
     * Copies de secours sur disque (unsaved/aside/&lt;uuid&gt;.yml) écrites ou reprises pendant ce démarrage, et la
     * version qu'elles contiennent : une copie est retirée dès qu'une version au moins aussi récente est écrite en base.
     */
    private final Map<UUID, Long> asideFiles = new ConcurrentHashMap<>();
    private final Object asideFileLock = new Object();
    /** Dernière écriture de chaque joueur mise dans sa file (les précédentes sont passées avant) : attendue à l'arrêt. */
    private final Map<UUID, CompletableFuture<Void>> asideWrites = new ConcurrentHashMap<>();
    /** Joueurs dont la dernière écriture a échoué : nouvel essai à la livraison suivante seulement, pas tous les 5 ticks. */
    private final Set<UUID> asideRetry = ConcurrentHashMap.newKeySet();

    /**
     * Met de côté au plus {@code amount} exemplaires de {@code template} pour le joueur et le prévient (une ligne dans
     * le chat par série, puis la barre d'action).
     *
     * @return le nombre mis de côté : 0 si c'est coupé, si sa liste n'est pas lue ou si elle est pleine
     */
    private int keepAside(Player player, ItemStack template, int amount) {
        if (!asideEnabled || amount <= 0) return 0;
        UUID uuid = player.getUniqueId();
        int kept = aside.add(uuid, template, amount, asideMaxStacks);
        if (kept > 0) notices.setAside(player, kept);
        if (kept < amount && aside.isOpen(uuid) && asideFullWarned.add(uuid)) {
            plugin.getLogger().warning("Objets mis de côté de " + player.getName() + " : liste pleine (" + asideMaxStacks
                + " piles), les dons suivants restent au sol (" + (amount - kept) + "x " + template.getType() + " d'abord)");
        }
        return kept;
    }

    /**
     * Tâche du fil principal (overflow.set_aside.delivery_interval_ticks) : chaque joueur qui a des objets mis de côté
     * reçoit ce qui tient maintenant dans son inventaire porté puis dans ses autres pages.
     */
    public void tickAside() {
        for (UUID uuid : aside.waiting()) {
            Player player = Bukkit.getPlayer(uuid);
            if (player != null) deliverAside(player);
        }
        asideRetry.clear();
        flushAside(null);
    }

    private void deliverAside(Player player) {
        UUID uuid = player.getUniqueId();
        // Mêmes règles que pour recevoir un don : jamais pendant un changement de page ou une mort, ni dans un
        // inventaire qui appartient à un autre plugin (monde interdit, parcours, arène), il serait remplacé à la sortie
        if (!isEligibleRecipient(player, player.getWorld())) return;
        PlayerInventoryData data = cache.get(uuid);
        if (data == null) return;
        // Inventaire et pages pleins (le cas courant) : seules les piles qui peuvent compléter une pile incomplète du
        // joueur sont essayées, jamais plus de ASIDE_STACKS_PER_DELIVERY à la fois
        List<ItemStack> partials = new ArrayList<>();
        boolean empty = hasEmptyRoom(player, data, partials);
        if (!empty && partials.isEmpty()) return;
        List<ItemStack> waiting = empty ? aside.copy(uuid, ASIDE_STACKS_PER_DELIVERY)
            : aside.copyMatching(uuid, partials, ASIDE_STACKS_PER_DELIVERY);
        if (waiting.isEmpty()) return;
        int[] delivered = new int[waiting.size()];
        int live = 0;
        int stored = 0;
        int firstPage = -1;
        for (int i = 0; i < waiting.size(); i++) {
            ItemStack stack = waiting.get(i);
            Placement placement = place(player, stack, stack.getAmount(), Integer.MAX_VALUE);
            delivered[i] = placement.total();
            live += placement.live();
            stored += placement.stored();
            if (placement.stored() > 0 && firstPage < 0) firstPage = placement.firstPage();
        }
        int total = live + stored;
        if (total <= 0) return;
        aside.consume(uuid, waiting, delivered);
        asideFullWarned.remove(uuid);
        // Inventaire porté et pages écrits avant la liste raccourcie, dans la même file : un arrêt brutal entre les deux
        // laisserait au pire un double pendant quelques millisecondes, jamais une perte
        performAlignedSave(player, data);
        asideRetry.remove(uuid);
        flushAside(Set.of(uuid));
        notices.asideDelivered(uuid);
        playSound(player, overflowSound, overflowVolume, overflowPitch);
        String page = String.valueOf(firstPage);
        String where = stored == 0 ? config.getMessage("set_aside_where_inventory")
            : live == 0 ? config.getMessage("set_aside_where_page", "%page%", page)
            : config.getMessage("set_aside_where_both", "%page%", page);
        MessageUtil.sendMessage(player, config.getMessage("set_aside_delivered",
            "%amount%", String.valueOf(total), "%where%", where));
        plugin.getLogger().info(total + " objet(s) mis de côté livré(s) à " + player.getName()
            + (stored > 0 ? " (dont " + stored + " dans ses pages)" : ""));
    }

    /**
     * Vrai s'il reste un emplacement vide où un objet peut arriver : inventaire porté (hors sélecteur), puis pages où
     * le rangement automatique peut poser. Sinon, les piles incomplètes trouvées vont dans {@code partials}.
     */
    private boolean hasEmptyRoom(Player player, PlayerInventoryData data, List<ItemStack> partials) {
        PlayerInventory inv = player.getInventory();
        ItemStack[] live = inv.getStorageContents();
        for (int i = 0; i < live.length && i < PAGE_SIZE; i++) {
            if (i == switcherSlot) continue;
            ItemStack slot = live[i];
            if (slot == null || slot.isEmpty()) return true;
            if (slot.getAmount() < SlotFiller.stackLimit(slot) && partials.size() < ASIDE_PARTIAL_TEMPLATES) partials.add(slot);
        }
        ItemStack offHand = inv.getItemInOffHand();
        if (!offHand.isEmpty() && offHand.getAmount() < SlotFiller.stackLimit(offHand)
            && partials.size() < ASIDE_PARTIAL_TEMPLATES) {
            partials.add(offHand);
        }
        return pagesOpen(player) && data.scanStoredRoom(switcherSlot, partials, ASIDE_PARTIAL_TEMPLATES);
    }

    /**
     * Met dans la file de chaque joueur concerné ({@code only}, ou tous si null) les listes qui ont changé ; celles dont
     * la dernière écriture a échoué attendent la tâche de livraison.
     */
    private void flushAside(Set<UUID> only) {
        Set<UUID> skip = asideRetry.isEmpty() ? Set.of() : Set.copyOf(asideRetry);
        for (AsideItems.Pending pending : aside.takeChanged(only, skip)) queueAsideWrite(pending);
    }

    /**
     * Écrit une copie de la liste dans la file du joueur. Réussie, elle retire la copie de secours qu'elle couvre ;
     * échouée, la liste part sur disque et sera remise dans la file au tour suivant.
     */
    private CompletableFuture<Void> queueAsideWrite(AsideItems.Pending pending) {
        UUID uuid = pending.uuid();
        CompletableFuture<Void> write = queueDb(uuid, () -> {
            plugin.getDatabaseManager().saveAside(uuid, pending.stacks(), pending.epoch());
            return null;
        });
        asideWrites.put(uuid, write);
        write.whenComplete((ignored, error) -> {
            asideWrites.remove(uuid, write);
            if (error == null) {
                aside.written(pending);
                asideWritten(pending);
                asideRetry.remove(uuid);
                return;
            }
            Throwable cause = error instanceof java.util.concurrent.CompletionException && error.getCause() != null
                ? error.getCause() : error;
            if (cause instanceof SessionSupersededException) {
                // Un autre serveur a repris le joueur : sa liste en base est la plus récente, jamais réécrite d'ici
                plugin.getLogger().log(Level.SEVERE, "Objets mis de côté de " + uuid + " : session dépassée par un autre"
                    + " serveur, liste gardée à part sur disque pour examen", cause);
                writeAsideFile(pending, true);
                return;
            }
            aside.failed(pending);
            asideRetry.add(uuid);
            plugin.getLogger().log(Level.SEVERE, "Objets mis de côté de " + uuid + " non écrits en base ("
                + pending.stacks().size() + " pile(s)) : liste gardée sur disque, nouvel essai au tour suivant", cause);
            writeAsideFile(pending, false);
        });
        return write;
    }

    private static File asideFolder(SHInventoryPages plugin) {
        return new File(unsavedFolder(plugin), "aside");
    }

    private static File asideFile(SHInventoryPages plugin, UUID uuid) {
        return new File(asideFolder(plugin), uuid + ".yml");
    }

    /** Écriture en base réussie : la copie de secours d'une version qu'elle couvre n'a plus lieu d'être. */
    private void asideWritten(AsideItems.Pending pending) {
        UUID uuid = pending.uuid();
        synchronized (asideFileLock) {
            Long onDisk = asideFiles.get(uuid);
            if (onDisk == null || onDisk > pending.version()) return;
            try {
                java.nio.file.Files.deleteIfExists(asideFile(plugin, uuid).toPath());
                asideFiles.remove(uuid);
            } catch (java.io.IOException e) {
                plugin.getLogger().log(Level.WARNING, "Copie de secours des objets mis de côté de " + uuid
                    + " écrite en base mais pas retirée du disque", e);
            }
        }
    }

    /**
     * Garde la liste sur disque : unsaved/aside/&lt;uuid&gt;.yml, reprise à la prochaine connexion du joueur à la
     * place de la liste en base (jamais en plus : c'est la plus récente) ; une copie plus récente déjà sur disque est
     * gardée. Session dépassée par un autre serveur : fichier à part, jamais repris tout seul.
     */
    private void writeAsideFile(AsideItems.Pending pending, boolean superseded) {
        UUID uuid = pending.uuid();
        synchronized (asideFileLock) {
            File file = superseded
                ? new File(asideFolder(plugin), uuid + "-" + pending.version() + ".superseded.yml")
                : asideFile(plugin, uuid);
            Long onDisk = asideFiles.get(uuid);
            if (!superseded && onDisk != null && onDisk > pending.version()) return;
            try {
                YamlConfiguration yaml = new YamlConfiguration();
                yaml.set("uuid", uuid.toString());
                yaml.set("version", pending.version());
                yaml.set("epoch", pending.epoch());
                yaml.set("items", ItemCodec.encodePage(pending.stacks().toArray(ItemStack[]::new), plugin.getLogger()));
                File folder = file.getParentFile();
                if (!folder.isDirectory() && !folder.mkdirs()) throw new IllegalStateException("cannot create " + folder);
                File temp = new File(folder, file.getName() + ".tmp");
                yaml.save(temp);
                java.nio.file.Files.move(temp.toPath(), file.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                if (!superseded) asideFiles.put(uuid, pending.version());
                plugin.getLogger().severe("Objets mis de côté de " + uuid + " gardés dans " + file.getPath());
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE, "CRITICAL: objets mis de côté de " + uuid + " ("
                    + pending.stacks().size() + " pile(s)) ni en base ni sur disque", e);
            }
        }
    }

    /**
     * Liste du joueur à son chargement : celle de la base, ou la copie de secours gardée sur disque quand une écriture
     * n'a pas pu se faire (plus récente que la base, elle la remplace). En mode réseau, la copie n'est reprise que si
     * aucun autre serveur n'a chargé le joueur depuis ; sinon elle est mise à part pour examen. Copie illisible : rien
     * n'est mis de côté pour ce joueur jusqu'à sa prochaine connexion, le fichier reste tel quel.
     */
    private void loadAside(Player player, List<ItemStack> stored) {
        UUID uuid = player.getUniqueId();
        long epoch = plugin.getDatabaseManager().sessionEpoch(uuid);
        synchronized (asideFileLock) {
            File file = asideFile(plugin, uuid);
            if (file.isFile()) {
                try {
                    YamlConfiguration yaml = new YamlConfiguration();
                    yaml.load(file);
                    long fileEpoch = yaml.getLong("epoch", -1L);
                    List<ItemStack> items = new ArrayList<>();
                    for (ItemStack item : ItemCodec.decodePage(yaml.getString("items", ""), 0)) {
                        if (item != null && !item.isEmpty()) items.add(item);
                    }
                    if (epoch < 0 || (fileEpoch >= 0 && epoch == fileEpoch + 1)) {
                        long version = aside.loaded(uuid, items, epoch, true);
                        asideFiles.put(uuid, version);
                        plugin.getLogger().warning("Objets mis de côté de " + player.getName() + " repris de "
                            + file.getPath() + " (" + items.size() + " pile(s)), à la place de la liste en base");
                        return;
                    }
                    String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
                    File apart = new File(file.getParentFile(), uuid + "-" + stamp + ".superseded.yml");
                    java.nio.file.Files.move(file.toPath(), apart.toPath());
                    plugin.getLogger().severe("Objets mis de côté de " + player.getName() + " : la copie de secours date"
                        + " d'avant un passage sur un autre serveur, mise à part dans " + apart.getPath() + " pour examen");
                } catch (Exception e) {
                    plugin.getLogger().log(Level.SEVERE, "Copie de secours des objets mis de côté de " + player.getName()
                        + " illisible (" + file.getPath() + ", gardée telle quelle) : rien n'est mis de côté pour ce"
                        + " joueur jusqu'à sa prochaine connexion", e);
                    return;
                }
            }
        }
        aside.loaded(uuid, stored, epoch, false);
    }

    /** Nombre d'objets mis de côté d'un joueur chargé ici, -1 s'il n'a pas de liste lue. */
    public int getAsideCount(UUID uuid) {
        return aside.count(uuid);
    }

    /**
     * Objets mis de côté d'un joueur, connecté ici ou non : la liste en mémoire si elle existe (plus récente que la
     * base), sinon une lecture dans la file du joueur. Le futur se termine sur le fil principal.
     */
    public CompletableFuture<List<ItemStack>> readAside(UUID uuid) {
        if (aside.isOpen(uuid)) return CompletableFuture.completedFuture(aside.copy(uuid, AsideItems.CODEC_LIMIT));
        CompletableFuture<List<ItemStack>> result = new CompletableFuture<>();
        queueDb(uuid, () -> plugin.getDatabaseManager().readAside(uuid)).whenCompleteAsync((items, error) -> {
            if (error != null) result.completeExceptionally(error);
            else result.complete(items);
        }, Bukkit.getScheduler().getMainThreadExecutor(plugin));
        return result;
    }

    /** Un joueur a ramassé des objets : la place qui leur était réservée est libérée. */
    public void consumeReservation(Player player, ItemStack picked, int amount) {
        Deque<Reservation> pending = reservations.get(player.getUniqueId());
        if (pending == null || amount <= 0) return;
        int left = amount;
        Iterator<Reservation> iterator = pending.iterator();
        while (iterator.hasNext() && left > 0) {
            Reservation reservation = iterator.next();
            if (!reservation.item.isSimilar(picked)) continue;
            Iterator<int[]> parts = reservation.parts.iterator();
            while (parts.hasNext() && left > 0) {
                int[] part = parts.next();
                int used = Math.min(part[0], left);
                part[0] -= used;
                left -= used;
                if (part[0] <= 0) parts.remove();
            }
            if (reservation.parts.isEmpty()) iterator.remove();
        }
        if (pending.isEmpty()) reservations.remove(player.getUniqueId());
    }

    public boolean isPickupIntoPages() {
        return overflowEnabled && pickupIntoPages;
    }

    /**
     * Ramassage vers les pages : le joueur touche un objet au sol dont son inventaire porté ne peut rien prendre
     * (PlayerAttemptPickupItemEvent, en MONITOR, après les règles de ramassage de l'île). L'objet est rangé dans ses
     * autres pages, en entier ou en partie, et l'entité est réduite d'autant. Le ramassage vanilla qui suit l'événement
     * n'ajoute alors rien à l'inventaire porté, et un empileur comme WildStacker relit la quantité de l'entité après
     * l'événement pour tenir sa propre réserve : rien n'est compté deux fois.
     */
    public void pickUpIntoPages(Player player, Item entity, int remaining) {
        UUID uuid = player.getUniqueId();
        int now = Bukkit.getCurrentTick();
        Integer until = pickupBackoff.get(uuid);
        if (until != null) {
            if (now < until) return;
            pickupBackoff.remove(uuid, until);
        }
        PlayerInventoryData data = cache.get(uuid);
        if (data == null || data.getMaxPages() <= 1) return;
        // Entité déjà retirée par un autre plugin, ou pas encore ramassable : rien à faire
        if (entity.isDead() || entity.getPickupDelay() > 0) return;
        ItemStack stack = entity.getItemStack();
        int amount = stack.getAmount();
        // Une partie tient dans l'inventaire porté : le ramassage vanilla la prend, le reste revient au tick suivant
        if (amount <= 0 || remaining < amount || isSwitcherItem(stack)) return;
        // Vérifié sur l'inventaire lui-même : un plugin qui simule un ramassage peut annoncer un reste faux
        PlayerInventory inv = player.getInventory();
        if (SlotFiller.capacity(inv.getStorageContents(), stack, switcherSlot) + offHandRoom(inv, stack) > 0) return;
        UUID owner = entity.getOwner();
        if (owner != null && !owner.equals(uuid)) return;
        if (!entity.canPlayerPickup() || !isEligibleRecipient(player, entity.getWorld())) return;
        if (!pickupRules.canPickUp(player, entity.getLocation())) return;
        Placement placement = place(player, stack, amount, 0);
        int stored = placement.stored();
        if (stored <= 0) {
            pickupBackoff.put(uuid, now + PICKUP_BACKOFF_TICKS);
            return;
        }
        if (stored >= amount) {
            // Entité du monde : animation de ramassage vue par les joueurs proches (une copie temporaire n'en a pas)
            if (entity.isValid()) player.playPickupItemAnimation(entity, amount);
            entity.remove();
        } else {
            ItemStack rest = stack.clone();
            rest.setAmount(amount - stored);
            entity.setItemStack(rest);
        }
        playSound(player, overflowSound, overflowVolume, overflowPitch);
        notices.stored(player, stored, placement.firstPage());
    }

    public boolean isOverflowEnabled() {
        return overflowEnabled;
    }

    public double getOverflowCaptureRadius() {
        return overflowRadius;
    }

    public boolean isCaptureBrokenBlockDrops() {
        return captureBrokenBlocks;
    }

    public double getLootRadius() {
        return lootRadius;
    }

    public double getExplosionRadius() {
        return explosionRadius;
    }

    /** Barres d'action du débordement en attente (tâche du fil principal). */
    public void flushOverflowNotices() {
        notices.flush();
        // Objets mis de côté écrits peu après chaque changement : un arrêt brutal n'en perd que les derniers instants
        flushAside(null);
    }

    // =========================================================================
    //  MORT
    // =========================================================================

    /** Retire les objets d'interface d'une liste de drops. */
    public void stripInterfaceItems(List<ItemStack> drops) {
        drops.removeIf(this::isSwitcherItem);
    }

    /**
     * Mort, en priorité MONITOR : la décision de garder l'inventaire (gamerule, parcours, autre plugin) est prise.
     * CURRENT : la page portée suit les règles du serveur, les autres pages sont gardées. ALL : les autres pages
     * accessibles tombent aussi (sauf pages figées : monde interdit, parcours). NONE : la page portée est gardée
     * (comme keepInventory pour ses 36 emplacements), l'armure et la main secondaire suivent les règles du serveur.
     */
    public void handleDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        stripInterfaceItems(event.getDrops());
        PlayerInventoryData data = cache.get(player.getUniqueId());
        if (data == null) return;
        // L'inventaire porté est encore plein pendant l'événement : copie de toutes les pages telles qu'avant la mort,
        // lue sans rien corriger (les drops sont déjà calculés à partir de ces piles)
        PageHistory pageHistory = history;
        if (pageHistory != null && pageHistory.isEnabled()) {
            Map<Integer, ItemStack[]> pages = data.copyAllPages();
            pages.put(data.getCurrentPage(), readLive(player.getInventory()));
            pageHistory.record(player, data, pages, PageHistory.Reason.DEATH);
        }
        if (event.getKeepInventory()) return;
        switch (deathMode) {
            case ALL -> {
                if (!pagesOpen(player)) break;
                List<ItemStack> extra = data.drainAccessibleStoredPages();
                if (!extra.isEmpty()) {
                    event.getDrops().addAll(extra);
                    // Pages vidées écrites tout de suite : elles ne doivent pas revenir après un arrêt brutal
                    saveSnapshot(data, false);
                }
            }
            case NONE -> keepWornPage(player, event);
            case CURRENT -> {
            }
        }
        // Après le vidage de l'inventaire par le serveur, la page courante est recapturée et écrite
        scheduleDeferredSave(player.getUniqueId());
    }

    /**
     * Garde les 36 emplacements portés en passant l'inventaire en keepInventory, puis refait à la main ce que le
     * serveur aurait fait du reste. Un objet des 36 emplacements encore dans les drops en est retiré et reste en
     * place. L'armure et la main secondaire encore dans les drops tombent : elles quittent l'inventaire. Un objet
     * qu'un autre plugin a placé dans itemsToKeep reste en place. Tout autre objet (retiré des drops par un plugin
     * qui s'en charge, malédiction de disparition) quitte l'inventaire, comme sans keepInventory.
     */
    private void keepWornPage(Player player, PlayerDeathEvent event) {
        List<ItemStack> drops = event.getDrops();
        List<ItemStack> keptByOthers = new ArrayList<>(event.getItemsToKeep());
        PlayerInventory inv = player.getInventory();
        event.setKeepInventory(true);
        for (int i = 0; i < PAGE_SIZE; i++) {
            // L'emplacement du sélecteur compris : un vrai objet qui s'y trouve tomberait ET resterait sinon
            ItemStack item = inv.getItem(i);
            if (item == null || item.isEmpty()) continue;
            boolean kept = !isSwitcherItem(item) && (removeOne(drops, item) || removeOne(keptByOthers, item));
            if (!kept) inv.setItem(i, null);
        }
        ItemStack[] armor = inv.getArmorContents();
        for (int i = 0; i < armor.length; i++) {
            if (armor[i] != null && !armor[i].isEmpty() && !removeOne(keptByOthers, armor[i])) armor[i] = null;
        }
        inv.setArmorContents(armor);
        ItemStack offHand = inv.getItemInOffHand();
        if (!offHand.isEmpty() && !removeOne(keptByOthers, offHand)) inv.setItemInOffHand(null);
    }

    private static boolean removeOne(List<ItemStack> drops, ItemStack item) {
        Iterator<ItemStack> iterator = drops.iterator();
        while (iterator.hasNext()) {
            ItemStack drop = iterator.next();
            if (drop != null && drop.equals(item)) {
                iterator.remove();
                return true;
            }
        }
        return false;
    }

    public void handleRespawn(Player player) {
        if (cache.get(player.getUniqueId()) == null) {
            if (!isLoading(player)) loadPlayerData(player);
        } else {
            updateSwitcherItem(player);
        }
    }

    // =========================================================================
    //  SÉLECTEUR DE PAGES
    // =========================================================================

    public void updateAllOnlineSwitcherItems() {
        Bukkit.getOnlinePlayers().forEach(this::updateSwitcherItem);
    }

    public void updateSwitcherItem(Player player) {
        if (player == null || !player.isOnline()) return;
        PlayerInventoryData data = cache.get(player.getUniqueId());
        ItemStack item;
        if (data == null) {
            item = createBarrierItem(readPageStamp(player.getInventory().getItem(switcherSlot)));
        } else if (!pagesOpen(player)) {
            item = createBarrierItem(data.getCurrentPage());
        } else {
            int page = data.getCurrentPage();
            item = createSwitcherItem(page, data.getMaxPages(), data.getIcon(page), data.getName(page));
        }
        placeInSwitcherSlot(player, item);
    }

    /**
     * Pose le sélecteur (ou la barrière) sur son emplacement. Un vrai objet qui s'y trouvait (ramassé pendant la
     * réapparition, posé par un autre plugin, emplacement changé...) est rangé ailleurs. Tant que les pages ne sont
     * pas chargées, il reste en place (l'emplacement est protégé) : il sera rangé avec elles, et il est enregistré
     * par Minecraft avec l'inventaire si le joueur part avant. Réparation silencieuse.
     */
    private void placeInSwitcherSlot(Player player, ItemStack item) {
        PlayerInventory inv = player.getInventory();
        ItemStack displaced = inv.getItem(switcherSlot);
        boolean realItem = displaced != null && !displaced.isEmpty() && !isSwitcherItem(displaced);
        if (realItem && !cache.containsKey(player.getUniqueId())) return;
        inv.setItem(switcherSlot, item);
        if (realItem) storeOrKeep(player, List.of(displaced), "objet trouvé sur l'emplacement du sélecteur");
    }

    /** /shinventorypages reload a changé l'emplacement du sélecteur : l'ancien est libéré, le nouveau est posé partout. */
    public void moveSwitcherSlot(int oldSlot) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            ItemStack old = player.getInventory().getItem(oldSlot);
            if (isSwitcherItem(old)) player.getInventory().setItem(oldSlot, null);
            updateSwitcherItem(player);
        }
    }

    public ItemStack createSwitcherItem(int currentPage, int maxPages) {
        return createSwitcherItem(currentPage, maxPages, null, null);
    }

    /**
     * Sélecteur de la page {@code currentPage}. Avec une icône, il en prend l'apparence (modèle d'objet, tête) mais
     * reste l'objet de switcher_item.material : aucun plugin, aucune recette, aucune vente ne peut le prendre pour
     * l'objet qu'il imite. Un client qui ne connaît pas les modèles d'objets voit le sélecteur par défaut. Avec un
     * nom de page, son nom est celui de switcher_item.name_with_page_name.
     */
    public ItemStack createSwitcherItem(int currentPage, int maxPages, ItemStack icon, String pageName) {
        ItemStack item = new ItemStack(switcherMaterial);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            if (pageName == null) {
                meta.displayName(MessageUtil.itemText(format(switcherName, currentPage, maxPages)));
            } else {
                // Nom choisi par le joueur : posé tel quel, jamais lu comme un texte à codes couleur
                meta.displayName(MessageUtil.itemText(format(switcherNamedName, currentPage, maxPages))
                    .replaceText(builder -> builder.matchLiteral("%page_name%").replacement(net.kyori.adventure.text.Component.text(pageName))));
            }
            List<String> lore = new ArrayList<>(switcherLore.size());
            for (String line : switcherLore) lore.add(format(line, currentPage, maxPages));
            meta.lore(MessageUtil.itemLines(lore));
            if (enchantGlow) meta.setEnchantmentGlintOverride(true);
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ENCHANTS);
            meta.getPersistentDataContainer().set(switcherKey, PersistentDataType.BYTE, (byte) 1);
            meta.getPersistentDataContainer().set(pageKey, PersistentDataType.INTEGER, currentPage);
            item.setItemMeta(meta);
        }
        int amount = amountEqualsPage ? currentPage : fixedAmount;
        item.setAmount(Math.max(1, Math.min(amount, item.getMaxStackSize())));
        if (icon != null && !icon.isEmpty()) {
            Key model = icon.getData(DataComponentTypes.ITEM_MODEL);
            item.setData(DataComponentTypes.ITEM_MODEL, model != null ? model : icon.getType().getKey());
            item.copyDataFrom(icon, InventoryManager::isIconDetail);
        }
        return item;
    }

    // =========================================================================
    //  RÉGLAGES DES PAGES : icône, nom et page réservée, choisis par le joueur
    // =========================================================================

    /** Composants gardés d'un objet choisi comme icône : son apparence seule. */
    private static boolean isIconComponent(DataComponentType type) {
        return type == DataComponentTypes.ITEM_MODEL || isIconDetail(type);
    }

    /** Apparence qui dépend d'un autre composant que le modèle : texture d'une tête, variante d'un pack de ressources. */
    private static boolean isIconDetail(DataComponentType type) {
        return type == DataComponentTypes.PROFILE || type == DataComponentTypes.CUSTOM_MODEL_DATA;
    }

    /** Vrai si le joueur peut prendre cet objet comme icône de page. */
    public boolean canBeIcon(ItemStack source) {
        return source != null && !source.isEmpty() && source.getType().isItem() && !isSwitcherItem(source)
            && source.getType() != barrierMaterial;
    }

    /**
     * Donne à la page {@code page} l'apparence de {@code source} (null : icône par défaut). L'objet n'est ni pris ni
     * copié : seuls son type et son apparence sont retenus.
     */
    public void setPageIcon(Player player, int page, ItemStack source) {
        PlayerInventoryData data = cache.get(player.getUniqueId());
        if (data == null || page < 1 || page > data.getMaxPages()) return;
        if (source == null) {
            data.setIcon(page, null);
        } else {
            if (!canBeIcon(source)) return;
            ItemStack icon = new ItemStack(source.getType());
            icon.copyDataFrom(source, InventoryManager::isIconComponent);
            data.setIcon(page, icon);
        }
        savePageSettings(data, page);
        if (page == data.getCurrentPage()) updateSwitcherItem(player);
    }

    /** Nomme la page (null : plus de nom). Le nom est contrôlé par l'appelant. */
    public void setPageName(Player player, int page, String name) {
        PlayerInventoryData data = cache.get(player.getUniqueId());
        if (data == null || page < 1 || page > data.getMaxPages()) return;
        data.setName(page, name);
        savePageSettings(data, page);
        if (page == data.getCurrentPage()) updateSwitcherItem(player);
    }

    /** Réserve la page ou la rend au rangement automatique ; rend son nouvel état. */
    public boolean togglePageReserved(Player player, int page) {
        PlayerInventoryData data = cache.get(player.getUniqueId());
        if (data == null || page < 1 || page > data.getMaxPages()) return false;
        boolean reserved = !data.isReserved(page);
        data.setReserved(page, reserved);
        savePageSettings(data, page);
        return reserved;
    }

    private void savePageSettings(PlayerInventoryData data, int page) {
        UUID uuid = data.getUuid();
        ItemStack icon = data.getIcon(page);
        PageSettingsRow row = new PageSettingsRow(icon != null ? ItemCodec.encodeItem(icon) : null, data.getName(page), data.isReserved(page));
        queueDb(uuid, () -> {
            plugin.getDatabaseManager().savePageSettings(uuid, page, row);
            return null;
        }).whenComplete((ignored, error) -> {
            if (error != null) plugin.getLogger().log(Level.WARNING, "Réglages de la page " + page + " de " + uuid + " non écrits", error);
        });
    }

    /** Réglages lus en base posés sur les pages chargées ; une icône illisible est ignorée (sélecteur par défaut). */
    private void applyPageSettings(PlayerInventoryData data, Map<Integer, PageSettingsRow> settings) {
        for (Map.Entry<Integer, PageSettingsRow> entry : settings.entrySet()) {
            PageSettingsRow row = entry.getValue();
            data.setReserved(entry.getKey(), row.reserved());
            data.setName(entry.getKey(), row.name());
            if (row.icon() == null || row.icon().isEmpty()) continue;
            try {
                data.setIcon(entry.getKey(), ItemCodec.decodeItem(row.icon()));
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Icône de la page " + entry.getKey() + " de " + data.getUuid() + " illisible : ignorée", e);
            }
        }
    }

    public ItemStack createBarrierItem(Integer page) {
        ItemStack item = new ItemStack(barrierMaterial);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(MessageUtil.itemText(barrierName));
            meta.lore(MessageUtil.itemLines(barrierLore));
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            meta.getPersistentDataContainer().set(switcherKey, PersistentDataType.BYTE, (byte) 1);
            if (page != null) meta.getPersistentDataContainer().set(pageKey, PersistentDataType.INTEGER, page);
            item.setItemMeta(meta);
        }
        return item;
    }

    private static String format(String text, int currentPage, int maxPages) {
        return text.replace("%current_page%", String.valueOf(currentPage)).replace("%max_pages%", String.valueOf(maxPages));
    }

    /** Page que représente l'inventaire porté, d'après le sélecteur (ou la barrière) enregistré avec lui. */
    private Integer readPageStamp(ItemStack item) {
        if (!isSwitcherItem(item)) return null;
        return item.getPersistentDataContainer().get(pageKey, PersistentDataType.INTEGER);
    }

    public boolean isSwitcherItem(ItemStack item) {
        return item != null && !item.isEmpty() && item.getPersistentDataContainer().has(switcherKey);
    }

    public boolean isBlacklistedWorld(String worldName) {
        return blacklistedWorlds.contains(worldName);
    }

    public int getSwitcherSlot() {
        return switcherSlot;
    }

    private void playSound(Player player, ConfigManager.SoundSpec spec) {
        if (player != null && spec != null) {
            player.playSound(player.getLocation(), spec.sound(), spec.volume(), spec.pitch());
        }
    }

    private void playSound(Player player, Sound sound, float volume, float pitch) {
        if (player != null && sound != null) {
            player.playSound(player.getLocation(), sound, volume, pitch);
        }
    }

    // =========================================================================
    //  PAGES OBTENUES
    // =========================================================================

    /** Changement des pages obtenues d'un joueur : valeurs en base et nombre de pages qui en découle, avant et après. */
    public record PagesChange(int extraBefore, int extraAfter, int pagesBefore, int pagesAfter) {
    }

    /** Pages accessibles avec {@code extraPages} pages obtenues : pages de base plus pages obtenues, plafonnées. */
    public int pagesFor(int extraPages) {
        int maxPossible = config.getMaxPossiblePages();
        int base = Math.min(config.getDefaultPages(), maxPossible);
        return (int) Math.max(1, Math.min((long) base + Math.max(0, extraPages), maxPossible));
    }

    /** Pages obtenues au plus : au-delà, inventory.max_possible_pages est atteint. */
    public int maxExtraPages() {
        int maxPossible = config.getMaxPossiblePages();
        return Math.max(0, maxPossible - Math.min(config.getDefaultPages(), maxPossible));
    }

    /**
     * Change les pages obtenues d'un joueur, connecté ou non, dans l'ordre de ses autres opérations en base. Si ses
     * pages sont chargées ici, son nombre de pages suit dès l'écriture validée (sélecteur, menu, message). Le futur
     * se termine sur le thread principal.
     *
     * @param change reçoit les pages obtenues en base et rend les nouvelles
     */
    public CompletableFuture<PagesChange> changeExtraPages(UUID uuid, IntUnaryOperator change) {
        CompletableFuture<PagesChange> result = new CompletableFuture<>();
        queueDb(uuid, () -> plugin.getDatabaseManager().changeExtraPages(uuid, change))
            .whenComplete((written, error) -> runOnMainThread(() -> {
                if (error != null) {
                    result.completeExceptionally(error);
                    return;
                }
                applyExtraPages(uuid, written.after());
                result.complete(new PagesChange(written.before(), written.after(), pagesFor(written.before()), pagesFor(written.after())));
            }));
        return result;
    }

    /** Pages obtenues d'un joueur : celles en mémoire s'il est chargé ici, sinon celles de la base. */
    public CompletableFuture<Integer> readExtraPages(UUID uuid) {
        PlayerInventoryData data = cache.get(uuid);
        if (data != null) return CompletableFuture.completedFuture(data.getExtraPages());
        CompletableFuture<Integer> result = new CompletableFuture<>();
        queueDb(uuid, () -> plugin.getDatabaseManager().readExtraPages(uuid))
            .whenComplete((extra, error) -> runOnMainThread(() -> {
                if (error != null) result.completeExceptionally(error);
                else result.complete(extra);
            }));
        return result;
    }

    /** Pages obtenues validées en base : appliquées au joueur s'il est chargé ici (sinon lues à son chargement). */
    private void applyExtraPages(UUID uuid, int extraPages) {
        PlayerInventoryData data = cache.get(uuid);
        Player player = Bukkit.getPlayer(uuid);
        if (data == null || player == null) return;
        data.setExtraPages(extraPages);
        refreshMaxPages(player);
    }

    /**
     * Met le nombre de pages accessibles d'un joueur chargé à jour d'après ses pages obtenues et la configuration.
     * Une page portée qui n'est plus accessible reste enregistrée sous son numéro, cachée, et le joueur porte la
     * dernière page accessible ; tant qu'il ne peut pas la quitter (mort, monde interdit, blocage, changement de page
     * en cours), le changement attend et est repris chaque seconde.
     */
    public void refreshMaxPages(Player player) {
        UUID uuid = player.getUniqueId();
        PlayerInventoryData data = cache.get(uuid);
        int oldMax = data != null ? data.getMaxPages() : 0;
        int newMax = data != null ? pagesFor(data.getExtraPages()) : 0;
        if (newMax == oldMax) {
            pendingPageCounts.remove(uuid);
            return;
        }
        boolean leavesWorn = data.getCurrentPage() > newMax;
        if (switching.contains(uuid) || player.isDead() || (leavesWorn && !pagesOpen(player))) {
            pendingPageCounts.add(uuid);
            return;
        }
        pendingPageCounts.remove(uuid);
        if (leavesWorn) captureLive(player, data);
        data.setMaxPages(newMax);
        List<ItemStack> leftovers = leavesWorn ? leaveHiddenPage(player, data) : new ArrayList<>();
        updateSwitcherItem(player);
        storeOrKeep(player, leftovers, "objets déplacés au changement du nombre de pages");
        if (leavesWorn) alignedSave(player, data);
        if (newMax > oldMax) {
            int amount = newMax - oldMax;
            MessageUtil.sendMessage(player, config.getMessage(amount == 1 ? "pages_obtained" : "pages_obtained_many",
                "%amount%", String.valueOf(amount), "%max_pages%", String.valueOf(newMax)));
        } else {
            MessageUtil.sendMessage(player, config.getMessage("max_pages_updated", "%max_pages%", String.valueOf(newMax)));
        }
        if (plugin.getPagesMenu() != null) plugin.getPagesMenu().refresh(player);
    }

    /** Nombre de pages de tous les joueurs chargés (configuration rechargée). */
    public void refreshAllMaxPages() {
        for (Player player : Bukkit.getOnlinePlayers()) refreshMaxPages(player);
    }

    /** Tâche de chaque seconde : changements de nombre de pages en attente (page portée à quitter plus tard). */
    public void refreshPendingPageCounts() {
        if (pendingPageCounts.isEmpty()) return;
        for (UUID uuid : new ArrayList<>(pendingPageCounts)) {
            Player player = Bukkit.getPlayer(uuid);
            if (player == null) pendingPageCounts.remove(uuid);
            else refreshMaxPages(player);
        }
    }

    /** Tâche périodique (inventory.capture_interval) : capture de l'inventaire porté de chaque joueur chargé. */
    public void captureAllLive() {
        for (Player player : Bukkit.getOnlinePlayers()) captureIfLoaded(player);
    }

    public PlayerInventoryData getPlayerData(UUID uuid) {
        return cache.get(uuid);
    }

    // =========================================================================
    //  API
    // =========================================================================

    private static void requireMainThread() {
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("SHInventoryPages: inventory changes must be made on the main thread");
        }
    }

    /** Instance gardée par un plugin après un rechargement de SHInventoryPages : plus rien ne doit passer par elle. */
    private boolean retired(String call) {
        if (plugin.isEnabled() && plugin.getInventoryManager() == this) return false;
        plugin.getLogger().warning("API SHInventoryPages appelée sur une instance arrêtée (" + call
            + ") : récupérez l'API à nouveau après un rechargement.");
        return true;
    }

    private boolean usableTarget(Player player) {
        return player.isOnline() && Bukkit.getPlayer(player.getUniqueId()) == player;
    }

    @Override
    public @NotNull Map<Integer, ItemStack> addItems(@NotNull Player player, @NotNull ItemStack... items) {
        requireMainThread();
        Map<Integer, ItemStack> leftovers = new HashMap<>();
        boolean usable = !retired("addItems") && usableTarget(player);
        int stored = 0;
        int firstPage = -1;
        for (int i = 0; i < items.length; i++) {
            ItemStack item = items[i];
            if (item == null || item.isEmpty()) continue;
            ItemStack template = item.clone();
            Placement placement = usable ? place(player, template, template.getAmount(), Integer.MAX_VALUE) : Placement.NONE;
            stored += placement.stored();
            if (firstPage < 0) firstPage = placement.firstPage();
            int left = template.getAmount() - placement.total();
            if (left > 0) {
                ItemStack rest = template.clone();
                rest.setAmount(left);
                leftovers.put(i, rest);
            }
        }
        if (stored > 0) notices.stored(player, stored, firstPage);
        return leftovers;
    }

    @Override
    public int getFreeSpace(@NotNull Player player, @NotNull ItemStack item) {
        requireMainThread();
        if (item.isEmpty() || retired("getFreeSpace") || !usableTarget(player)) return 0;
        int free = liveRoom(player, item);
        PlayerInventoryData data = cache.get(player.getUniqueId());
        if (data != null && pagesOpen(player)) free += data.storedCapacity(item, switcherSlot);
        return free;
    }

    @Override
    public int countItems(@NotNull Player player, @NotNull ItemStack item) {
        requireMainThread();
        if (item.isEmpty() || retired("countItems") || !usableTarget(player)) return 0;
        int count = 0;
        PlayerInventory inv = player.getInventory();
        for (int i = 0; i < PAGE_SIZE; i++) {
            ItemStack slot = inv.getItem(i);
            if (i != switcherSlot && slot != null && slot.isSimilar(item)) count += slot.getAmount();
        }
        ItemStack offHand = inv.getItemInOffHand();
        if (offHand.isSimilar(item)) count += offHand.getAmount();
        PlayerInventoryData data = cache.get(player.getUniqueId());
        if (data != null && pagesOpen(player)) count += data.countStored(item);
        return count;
    }

    @Override
    public @NotNull Map<Integer, ItemStack> removeItems(@NotNull Player player, @NotNull ItemStack... items) {
        requireMainThread();
        Map<Integer, ItemStack> leftovers = new HashMap<>();
        boolean usable = !retired("removeItems") && usableTarget(player) && !switching.contains(player.getUniqueId());
        PlayerInventoryData data = usable ? cache.get(player.getUniqueId()) : null;
        boolean pages = data != null && pagesOpen(player);
        PlayerInventory inv = player.getInventory();
        for (int index = 0; index < items.length; index++) {
            ItemStack item = items[index];
            if (item == null || item.isEmpty()) continue;
            int remaining = item.getAmount();
            if (usable) {
                for (int i = 0; i < PAGE_SIZE && remaining > 0; i++) {
                    if (i == switcherSlot) continue;
                    ItemStack slot = inv.getItem(i);
                    if (slot == null || !slot.isSimilar(item)) continue;
                    int taken = Math.min(slot.getAmount(), remaining);
                    remaining -= taken;
                    if (taken == slot.getAmount()) {
                        inv.setItem(i, null);
                    } else {
                        ItemStack rest = slot.clone();
                        rest.setAmount(slot.getAmount() - taken);
                        inv.setItem(i, rest);
                    }
                }
                ItemStack offHand = inv.getItemInOffHand();
                if (remaining > 0 && offHand.isSimilar(item)) {
                    int taken = Math.min(offHand.getAmount(), remaining);
                    remaining -= taken;
                    if (taken == offHand.getAmount()) {
                        inv.setItemInOffHand(null);
                    } else {
                        ItemStack rest = offHand.clone();
                        rest.setAmount(offHand.getAmount() - taken);
                        inv.setItemInOffHand(rest);
                    }
                }
                if (remaining > 0 && pages) {
                    int taken = data.removeStored(item, remaining);
                    if (taken > 0) {
                        remaining -= taken;
                        scheduleDeferredSave(player.getUniqueId());
                    }
                }
            }
            if (remaining > 0) {
                ItemStack rest = item.clone();
                rest.setAmount(remaining);
                leftovers.put(index, rest);
            }
        }
        return leftovers;
    }

    @Override
    public @NotNull PageTake takeFromStoredPages(@NotNull Player player, @NotNull ItemStack item, int amount) {
        requireMainThread();
        if (item.isEmpty() || amount <= 0 || retired("takeFromStoredPages") || !usableTarget(player) || player.isDead()) {
            return PageTake.NONE;
        }
        UUID uuid = player.getUniqueId();
        PlayerInventoryData data = cache.get(uuid);
        if (data == null || switching.contains(uuid) || !pagesOpen(player)) return PageTake.NONE;
        PlayerInventoryData.StoredTake take = data.takeStored(item, Math.min(amount, SlotFiller.stackLimit(item)));
        if (take.taken() <= 0) return PageTake.NONE;
        // Page modifiée et inventaire porté écrits ensemble peu après, comme après removeItems
        scheduleDeferredSave(uuid);
        ItemStack stack = take.sample().clone();
        stack.setAmount(take.taken());
        return new PageTake(stack, take.firstPage());
    }

    @Override
    public int applyToStoredPages(@NotNull Player player, @NotNull String operation, @NotNull IntConsumer action) {
        requireMainThread();
        if (retired("applyToStoredPages") || !usableTarget(player) || player.isDead()) return 0;
        UUID uuid = player.getUniqueId();
        PlayerInventoryData data = cache.get(uuid);
        if (data == null || switching.contains(uuid) || !pagesOpen(player)) return 0;
        captureLive(player, data);
        int worn = data.getCurrentPage();
        List<Integer> targets = new ArrayList<>();
        for (int n = 1; n <= data.getMaxPages(); n++) {
            if (n == worn || data.isLocked(n)) continue;
            ItemStack[] page = data.getPage(n);
            if (page != null && !isEmptyPage(page)) targets.add(n);
        }
        if (targets.isEmpty()) return 0;
        recordHistory(player, data, PageHistory.Reason.OPERATION);
        PlayerInventory inv = player.getInventory();
        ItemStack[] wornContents = readLive(inv);
        ItemStack switcher = inv.getItem(switcherSlot);
        ItemStack savedSwitcher = switcher != null ? switcher.clone() : null;
        List<ItemStack> displaced = new ArrayList<>();
        int processed = 0;
        RuntimeException failure = null;
        switching.add(uuid);
        // Une déconnexion pendant l'opération remet d'abord l'inventaire porté (unload)
        swapWorn.put(uuid, wornContents);
        try {
            for (int n : targets) {
                // Objet enregistré sur l'index du sélecteur (emplacement changé depuis) : il ne peut pas être posé, il est
                // rangé ailleurs à la fin plutôt que perdu
                ItemStack[] page = data.getPage(n);
                ItemStack reserved = page[switcherSlot];
                if (reserved != null && !reserved.isEmpty()) {
                    if (!isSwitcherItem(reserved)) displaced.add(reserved.clone());
                    data.clearSlot(n, switcherSlot);
                }
                writeLive(inv, data.getPage(n));
                try {
                    action.accept(n);
                } catch (RuntimeException e) {
                    failure = e;
                } finally {
                    // Ce que l'opération a posé sur l'emplacement du sélecteur est rangé ailleurs, et le sélecteur remis ;
                    // un sélecteur qu'elle a déplacé ailleurs n'entre jamais dans la page
                    ItemStack onSwitcher = inv.getItem(switcherSlot);
                    if (onSwitcher != null && !onSwitcher.isEmpty() && !isSwitcherItem(onSwitcher)) displaced.add(onSwitcher.clone());
                    inv.setItem(switcherSlot, savedSwitcher != null ? savedSwitcher.clone() : null);
                    for (int i = 0; i < PAGE_SIZE; i++) {
                        if (i != switcherSlot && isSwitcherItem(inv.getItem(i))) inv.setItem(i, null);
                    }
                    data.setPage(n, readLive(inv));
                    processed++;
                }
                if (failure != null) break;
            }
        } finally {
            writeLive(inv, wornContents);
            swapWorn.remove(uuid);
            switching.remove(uuid);
            updateSwitcherItem(player);
            player.updateInventory();
            storeOrKeep(player, displaced, "objets posés sur l'emplacement du sélecteur par " + operation);
            plugin.getLogger().info(operation + " : " + processed + " page(s) de " + player.getName() + " traitée(s)");
            // Pages et fichier joueur écrits ensemble, même après une erreur de l'opération : un arrêt brutal ne peut pas
            // opposer des pages déjà modifiées à un inventaire porté d'un autre moment
            alignedSave(player, data);
        }
        if (failure != null) throw failure;
        return processed;
    }

    private static boolean isEmptyPage(ItemStack[] page) {
        for (ItemStack item : page) {
            if (item != null && !item.isEmpty()) return false;
        }
        return true;
    }

    /** Pose une page dans les emplacements 0 à 35 de l'inventaire porté, sauf celui du sélecteur. */
    private void writeLive(PlayerInventory inv, ItemStack[] contents) {
        for (int i = 0; i < PAGE_SIZE; i++) {
            if (i == switcherSlot) continue;
            ItemStack item = contents != null && i < contents.length ? contents[i] : null;
            inv.setItem(i, item != null && !item.isEmpty() ? item.clone() : null);
        }
    }

    // =========================================================================
    //  RESTAURATION D'UNE SAUVEGARDE
    // =========================================================================

    /**
     * Issue d'une restauration demandée par le staff : le joueur doit être connecté ici. REFUSED : la page visée
     * n'existe pas ou est verrouillée, le coffre ne peut pas la recevoir. NO_HISTORY : sans sauvegarde « avant une
     * restauration » on ne remplace rien.
     */
    public enum RestoreResult {DONE, OFFLINE, BUSY, REFUSED, NO_HISTORY, FAILED}

    /** Ce que la restauration remplace chez le joueur. */
    @FunctionalInterface
    private interface Restoration {
        void apply(Player player, PlayerInventoryData data);
    }

    /** Page {@code page} remplacée par celle d'une sauvegarde (dans l'inventaire porté si c'est la page portée). */
    public CompletableFuture<RestoreResult> restorePage(UUID uuid, int page, ItemStack[] contents) {
        return restore(uuid, "la page " + page, data -> restorablePage(data, page), (player, data) -> writePage(player, data, page, pageCopy(contents)));
    }

    /**
     * Inventaire porté d'une sauvegarde rendu : ses 36 emplacements retournent dans la page qu'il occupait alors
     * ({@code page}, pas forcément celle que le joueur porte maintenant : rien n'est jamais copié dans une autre
     * page), l'armure et la main secondaire sont remplacées sur le joueur quand la sauvegarde les a ({@code armor} non null).
     */
    public CompletableFuture<RestoreResult> restoreWorn(UUID uuid, int page, ItemStack[] contents, ItemStack[] armor, ItemStack offHand) {
        ItemStack[] copy = pageCopy(contents);
        ItemStack[] armorCopy = armor == null ? null : new ItemStack[4];
        if (armorCopy != null) {
            for (int i = 0; i < 4 && i < armor.length; i++) armorCopy[i] = armor[i] != null && !armor[i].isEmpty() ? armor[i].clone() : null;
        }
        ItemStack offCopy = offHand != null && !offHand.isEmpty() ? offHand.clone() : null;
        return restore(uuid, "l'inventaire porté (page " + page + ")", data -> restorablePage(data, page), (player, data) -> {
            writePage(player, data, page, copy);
            if (armorCopy != null) {
                PlayerInventory inv = player.getInventory();
                inv.setArmorContents(armorCopy);
                inv.setItemInOffHand(offCopy);
                player.updateInventory();
                captureLive(player, data);
            }
        });
    }

    /** Coffre de l'End remplacé par celui d'une sauvegarde (refusé s'il est plus grand que le coffre actuel). */
    public CompletableFuture<RestoreResult> restoreEnderChest(UUID uuid, ItemStack[] contents) {
        ItemStack[] copy = new ItemStack[contents.length];
        for (int i = 0; i < copy.length; i++) copy[i] = contents[i] != null && !contents[i].isEmpty() ? contents[i].clone() : null;
        return restore(uuid, "le coffre de l'End", data -> true, (player, data) -> {
            org.bukkit.inventory.Inventory chest = player.getEnderChest();
            chest.clear();
            for (int i = 0; i < copy.length && i < chest.getSize(); i++) chest.setItem(i, copy[i]);
        }, player -> {
            int size = player.getEnderChest().getSize();
            for (int i = size; i < copy.length; i++) if (copy[i] != null) return false;
            return true;
        });
    }

    /** Niveau et progression d'expérience remplacés par ceux d'une sauvegarde. */
    public CompletableFuture<RestoreResult> restoreExperience(UUID uuid, int level, float progress) {
        return restore(uuid, "l'expérience", data -> true, (player, data) -> {
            player.setLevel(Math.max(0, level));
            player.setExp(Math.max(0f, Math.min(0.999f, progress)));
        });
    }

    /** Une page qu'on peut remplacer : elle existe pour ce joueur et n'est ni verrouillée ni illisible (ses données brutes restent). */
    private static boolean restorablePage(PlayerInventoryData data, int page) {
        return page >= 1 && page <= data.getMaxPages() && !data.isLocked(page);
    }

    private void writePage(Player player, PlayerInventoryData data, int page, ItemStack[] copy) {
        List<ItemStack> displaced = takeSwitcherSlot(copy);
        if (page == data.getCurrentPage()) {
            writeLive(player.getInventory(), copy);
            player.updateInventory();
            captureLive(player, data);
        } else {
            data.replaceStoredPage(page, copy);
        }
        storeOrKeep(player, displaced, "restauration de la page " + page);
    }

    private static ItemStack[] pageCopy(ItemStack[] contents) {
        ItemStack[] copy = new ItemStack[PAGE_SIZE];
        for (int i = 0; i < PAGE_SIZE && i < contents.length; i++) {
            copy[i] = contents[i] != null && !contents[i].isEmpty() ? contents[i].clone() : null;
        }
        return copy;
    }

    /** Un objet sauvegardé sur l'emplacement du sélecteur n'est jamais perdu : retiré de la copie, il est rangé ailleurs ensuite. */
    private List<ItemStack> takeSwitcherSlot(ItemStack[] copy) {
        List<ItemStack> displaced = new ArrayList<>();
        if (copy[switcherSlot] != null && !isSwitcherItem(copy[switcherSlot])) displaced.add(copy[switcherSlot]);
        copy[switcherSlot] = null;
        return displaced;
    }

    private CompletableFuture<RestoreResult> restore(UUID uuid, String what, java.util.function.Predicate<PlayerInventoryData> allowed, Restoration restoration) {
        return restore(uuid, what, allowed, restoration, player -> true);
    }

    /**
     * Restauration d'un joueur connecté. Sur le thread principal (le clic du staff arrive sur le fil de son monde ;
     * le joueur visé peut être dans un autre) : on ferme son inventaire ouvert (curseur et grille d'artisanat rendus à
     * son inventaire), on prend son état actuel, et on l'écrit dans l'historique (cause « avant une restauration »,
     * toujours, même si ce nombre est réglé à 0). Rien n'est remplacé avant que cette écriture soit validée ; alors, sur
     * le thread principal, l'état du joueur est relu : s'il a changé entre-temps, rien n'est remplacé (BUSY). Le contenu
     * est remplacé, jamais complété : rien n'est dupliqué.
     */
    private CompletableFuture<RestoreResult> restore(UUID uuid, String what, java.util.function.Predicate<PlayerInventoryData> allowed,
                                                     Restoration restoration, java.util.function.Predicate<Player> playerAllowed) {
        CompletableFuture<RestoreResult> result = new CompletableFuture<>();
        PageHistory pageHistory = history;
        if (pageHistory == null || !pageHistory.isEnabled()) {
            result.complete(RestoreResult.NO_HISTORY);
            return result;
        }
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                try {
                    Player player = Bukkit.getPlayer(uuid);
                    if (player == null) {
                        result.complete(RestoreResult.OFFLINE);
                        return;
                    }
                    PlayerInventoryData data = prepareRestore(player);
                    if (data == null) {
                        result.complete(RestoreResult.BUSY);
                        return;
                    }
                    if (!allowed.test(data) || !playerAllowed.test(player)) {
                        result.complete(RestoreResult.REFUSED);
                        return;
                    }
                    var before = pageHistory.capture(player, data, data.copyAllPages(), PageHistory.Reason.RESTORE);
                    String hash = pageHistory.hashOf(before);
                    pageHistory.recordNow(before).whenComplete((written, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
                        try {
                            result.complete(applyRestore(uuid, what, pageHistory, hash, error == null, restoration));
                        } catch (RuntimeException e) {
                            plugin.getLogger().log(Level.SEVERE, "Restauration de " + what + " de " + uuid + " échouée", e);
                            result.complete(RestoreResult.FAILED);
                        }
                    }));
                } catch (RuntimeException | java.io.IOException e) {
                    plugin.getLogger().log(Level.SEVERE, "Restauration de " + what + " de " + uuid + " échouée", e);
                    result.complete(RestoreResult.FAILED);
                }
            });
        } catch (RuntimeException e) {
            result.complete(RestoreResult.FAILED);
        }
        return result;
    }

    /** Joueur prêt à être restauré (inventaire ouvert fermé, page portée relue), ou null s'il change de page, est mort ou porte un inventaire qui n'est pas à nous. */
    private PlayerInventoryData prepareRestore(Player player) {
        UUID uuid = player.getUniqueId();
        PlayerInventoryData data = cache.get(uuid);
        // Pages figées (parcours, monde interdit) : l'inventaire porté appartient à un autre plugin, qui le remettra
        if (data == null || switching.contains(uuid) || player.isDead() || !pagesOpen(player)) return null;
        player.closeInventory();
        captureLive(player, data);
        return data;
    }

    private RestoreResult applyRestore(UUID uuid, String what, PageHistory pageHistory, String hash, boolean written, Restoration restoration) {
        if (!written) return RestoreResult.FAILED;
        Player player = Bukkit.getPlayer(uuid);
        if (player == null) return RestoreResult.OFFLINE;
        PlayerInventoryData data = prepareRestore(player);
        if (data == null) return RestoreResult.BUSY;
        String now;
        try {
            now = pageHistory.hashOf(pageHistory.capture(player, data, data.copyAllPages(), PageHistory.Reason.RESTORE));
        } catch (java.io.IOException e) {
            plugin.getLogger().log(Level.SEVERE, "Relecture de " + player.getName() + " avant restauration échouée", e);
            return RestoreResult.FAILED;
        }
        // Le joueur a bougé depuis la sauvegarde « avant une restauration » : elle ne le représente plus
        if (!now.equals(hash)) return RestoreResult.BUSY;
        restoration.apply(player, data);
        plugin.getLogger().warning("Restauration de " + what + " de " + player.getName() + " depuis l'historique");
        alignedSave(player, data);
        return RestoreResult.DONE;
    }

    @Override
    public boolean arePagesOpen(@NotNull Player player) {
        return !retired("arePagesOpen") && cache.containsKey(player.getUniqueId()) && pagesOpen(player);
    }

    @Override
    public boolean isLoaded(@NotNull Player player) {
        return !retired("isLoaded") && cache.containsKey(player.getUniqueId());
    }

    @Override
    public int getCurrentPage(@NotNull Player player) {
        if (retired("getCurrentPage")) return 0;
        PlayerInventoryData data = cache.get(player.getUniqueId());
        return data != null ? data.getCurrentPage() : 0;
    }

    @Override
    public int getMaxPages(@NotNull Player player) {
        if (retired("getMaxPages")) return 0;
        PlayerInventoryData data = cache.get(player.getUniqueId());
        return data != null ? data.getMaxPages() : 0;
    }

    @Override
    public void blockPageSwitching(@NotNull Player player, @NotNull String blockIdentifier) {
        if (retired("blockPageSwitching")) return;
        // Ensemble concurrent : l'API peut être appelée hors du thread principal
        apiBlocks.computeIfAbsent(player.getUniqueId(), k -> ConcurrentHashMap.newKeySet()).add(blockIdentifier);
        refreshSwitcherLater(player);
    }

    @Override
    public void unblockPageSwitching(@NotNull Player player, @NotNull String blockIdentifier) {
        if (retired("unblockPageSwitching")) return;
        boolean[] removed = {false};
        // Retrait atomique : un blocage ajouté en même temps ne peut pas être perdu avec l'ensemble vidé
        apiBlocks.computeIfPresent(player.getUniqueId(), (key, blocks) -> {
            removed[0] = blocks.remove(blockIdentifier);
            return blocks.isEmpty() ? null : blocks;
        });
        if (removed[0]) refreshSwitcherLater(player);
    }

    private void refreshSwitcherLater(Player player) {
        if (Bukkit.isPrimaryThread()) {
            updateSwitcherItem(player);
        } else {
            Bukkit.getScheduler().runTask(plugin, () -> updateSwitcherItem(player));
        }
    }

    @Override
    public boolean isPageSwitchingApiBlocked(@NotNull Player player) {
        return !retired("isPageSwitchingApiBlocked") && apiBlocked(player);
    }

    @Override
    public boolean isPageSwitchingBlockedBy(@NotNull Player player, @NotNull String blockIdentifier) {
        if (retired("isPageSwitchingBlockedBy")) return false;
        Set<String> blocks = apiBlocks.get(player.getUniqueId());
        return blocks != null && blocks.contains(blockIdentifier);
    }
}
