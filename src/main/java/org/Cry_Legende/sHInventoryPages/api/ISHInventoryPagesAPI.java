package org.Cry_Legende.sHInventoryPages.api;

import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;

/**
 * API de SHInventoryPages. Disponible par {@code SHInventoryPages#getApi()} ou par le ServicesManager de Bukkit
 * ({@code Bukkit.getServicesManager().load(ISHInventoryPagesAPI.class)}).
 */
public interface ISHInventoryPagesAPI {

    /**
     * Donne des objets à un joueur en utilisant toutes ses pages, à la place de {@code Inventory#addItem} :
     * piles partielles puis emplacements libres de l'inventaire porté, puis piles partielles et emplacements libres
     * de ses autres pages débloquées (page 1, 2... sauf la page portée). Les quantités au-delà de la taille de pile
     * sont découpées ({@code max_stack_size} de l'objet respecté) ; jamais sur l'emplacement du sélecteur.
     *
     * <p>Thread principal uniquement. Contrat de {@code Inventory#addItem} : la valeur rendue associe l'index de
     * chaque objet qui n'a pas trouvé de place à ce qui en reste (quantité éventuellement supérieure à une pile).
     * Le joueur est prévenu (message configurable) quand des objets partent dans une autre page. Tant que ses pages
     * ne sont pas chargées, seul l'inventaire porté est utilisé.</p>
     *
     * @return les restes, vide si tout a été rangé
     */
    @NotNull Map<Integer, ItemStack> addItems(@NotNull Player player, @NotNull ItemStack... items);

    /** Nombre d'exemplaires de {@code item} que l'inventaire porté et les autres pages peuvent encore recevoir. */
    int getFreeSpace(@NotNull Player player, @NotNull ItemStack item);

    /**
     * Exemplaires d'un objet ({@code isSimilar}) dans l'inventaire porté (emplacements 0 à 35 et main secondaire,
     * comme {@link #addItems}) et dans les autres pages accessibles : de quoi vérifier qu'un joueur possède des objets
     * rangés en page 2, 3... Thread principal.
     */
    int countItems(@NotNull Player player, @NotNull ItemStack item);

    /**
     * Retire des objets de l'inventaire porté (emplacements 0 à 35, puis main secondaire) puis des autres pages
     * accessibles par numéro croissant, à la place de {@code Inventory#removeItem}. Thread principal ; pages figées
     * (parcours, monde interdit) : inventaire porté seulement.
     *
     * @return ce qui n'a pas pu être retiré, par index (contrat de {@code Inventory#removeItem})
     */
    @NotNull Map<Integer, ItemStack> removeItems(@NotNull Player player, @NotNull ItemStack... items);

    /**
     * Retire au plus {@code amount} exemplaires d'un objet ({@code isSimilar}) des autres pages accessibles du joueur,
     * jamais de l'inventaire porté, et les rend en une seule pile : de quoi remplir un emplacement de l'inventaire
     * porté avec ce qui est rangé ailleurs. Pages parcourues par numéro croissant, une pile partielle puis la suivante ;
     * les pages réservées par le joueur (rangement automatique coupé) sont sautées, comme pour {@link #addItems}.
     * Au plus une pile de l'objet ({@code max_stack_size}) est rendue, même si {@code amount} est plus grand.
     *
     * <p>Thread principal. Rien n'est retiré tant que les pages ne sont pas chargées, si elles sont figées (parcours,
     * monde interdit) ou en train de changer. La page modifiée est écrite en base peu après, avec l'inventaire porté.
     * L'appelant doit poser la pile rendue : sinon les objets sont perdus.</p>
     *
     * @return la pile retirée et la première page d'où elle vient, {@link PageTake#NONE} si rien n'a été retiré
     */
    @NotNull PageTake takeFromStoredPages(@NotNull Player player, @NotNull ItemStack item, int amount);

    /**
     * Copies des objets rangés dans les autres pages accessibles du joueur, jamais ceux de l'inventaire porté : de quoi les
     * regarder sans rien déplacer ni rien garder dans l'historique. Les pages réservées par le joueur (rangement automatique
     * coupé) sont sautées, comme pour {@link #takeFromStoredPages}.
     *
     * <p>Thread principal. Liste vide si les pages ne sont pas chargées, sont figées (parcours, monde interdit) ou en train
     * de changer.</p>
     */
    @NotNull List<ItemStack> storedItems(@NotNull Player player);

    /**
     * Les pages rangées d'un joueur, connecté ou non, pour les montrer (outils du staff) : lues en mémoire s'il est
     * connecté, sinon en base, sans rien changer à ce qui est enregistré.
     *
     * <p>Thread principal. Le futur se termine sur le thread principal ; il échoue si les pages du joueur sont en train
     * de se charger ou si la base ne répond pas.</p>
     */
    @NotNull CompletableFuture<StoredPages> readPages(@NotNull UUID uuid);

    /**
     * Applique une opération faite pour l'inventaire porté (vente de tout l'inventaire, tri...) à chacune des autres
     * pages accessibles du joueur, l'une après l'autre : la page est posée dans les emplacements 0 à 35 (sauf celui du
     * sélecteur), {@code action} reçoit son numéro et peut modifier l'inventaire comme il le ferait pour l'inventaire
     * porté, puis ce qui reste devient la page. L'armure et la main secondaire ne bougent pas. Tout se passe dans le
     * même tick : l'inventaire porté est remis tel quel à la fin, même si {@code action} lève une exception. Une copie
     * de toutes les pages est gardée dans l'historique juste avant.
     *
     * <p>Thread principal. Rien n'est fait si les pages ne sont pas chargées, sont figées (parcours, monde interdit)
     * ou en train de changer. Les pages vides sont sautées. Les pages sont écrites en base juste après.</p>
     *
     * @param operation nom court de l'opération, gardé dans l'historique et dans la console
     * @return nombre de pages traitées
     */
    int applyToStoredPages(@NotNull Player player, @NotNull String operation, @NotNull IntConsumer action);

    /**
     * Vrai si les pages du joueur sont chargées et ouvertes : faux dans un monde interdit ou pendant un blocage
     * (parcours, arène), quand l'inventaire porté appartient à un autre plugin qui le remettra lui-même.
     */
    boolean arePagesOpen(@NotNull Player player);

    /** Vrai quand les pages du joueur sont chargées. */
    boolean isLoaded(@NotNull Player player);

    /** Page portée, ou 0 si les pages ne sont pas chargées. */
    int getCurrentPage(@NotNull Player player);

    /** Nombre de pages débloquées, ou 0 si les pages ne sont pas chargées. */
    int getMaxPages(@NotNull Player player);

    /**
     * Blocks page switching for the specified player due to a given reason/identifier.
     * If switching is blocked, the barrier item will be shown, and page switching attempts will fail.
     * Multiple identifiers can block the same player; switching will be unblocked only when all identifiers are removed.
     *
     * @param player          The player for whom to block page switching.
     * @param blockIdentifier A unique string identifying the source or reason for the block (e.g., "myplugin_combat_lock").
     *                        It's recommended to prefix this with your plugin's name.
     */
    void blockPageSwitching(@NotNull Player player, @NotNull String blockIdentifier);

    /**
     * Unblocks page switching for the specified player for a given reason/identifier.
     * If this was the last active block identifier for the player, page switching will be re-enabled
     * (unless blacklisted by world or other permanent restrictions).
     *
     * @param player          The player for whom to unblock page switching.
     * @param blockIdentifier The unique string identifier that was used to block switching.
     */
    void unblockPageSwitching(@NotNull Player player, @NotNull String blockIdentifier);

    /**
     * Checks if page switching is currently blocked for the player by any API-driven block.
     * This does not consider world blacklists.
     */
    boolean isPageSwitchingApiBlocked(@NotNull Player player);

    /** Checks if page switching is currently blocked for the player by a specific API-driven block identifier. */
    boolean isPageSwitchingBlockedBy(@NotNull Player player, @NotNull String blockIdentifier);
}
