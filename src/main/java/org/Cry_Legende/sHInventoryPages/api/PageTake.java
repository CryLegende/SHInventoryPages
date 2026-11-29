package org.Cry_Legende.sHInventoryPages.api;

import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;

/**
 * Pile retirée des autres pages d'un joueur par {@link ISHInventoryPagesAPI#takeFromStoredPages}.
 *
 * @param item pile retirée, vide si rien n'a été retiré
 * @param page première page d'où viennent les objets, 0 si rien n'a été retiré
 */
public record PageTake(@NotNull ItemStack item, int page) {

    /** Rien n'a été retiré. */
    public static final PageTake NONE = new PageTake(ItemStack.empty(), 0);

    public boolean isEmpty() {
        return item.isEmpty();
    }
}
