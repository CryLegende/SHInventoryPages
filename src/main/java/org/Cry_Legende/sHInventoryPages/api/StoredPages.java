package org.Cry_Legende.sHInventoryPages.api;

import org.bukkit.inventory.ItemStack;

import java.util.Map;
import java.util.Set;

/**
 * Les pages rangées d'un joueur, pour les regarder : des copies, rien ne suit ce qu'on en fait.
 *
 * @param currentPage page portée ; son contenu est l'inventaire du joueur, elle n'est pas dans {@code pages}
 * @param maxPages    nombre de pages débloquées
 * @param pages       contenu (36 emplacements) des autres pages enregistrées, réservées et cachées comprises
 * @param unreadable  pages que cette version ne sait pas lire : laissées intactes en base
 */
public record StoredPages(int currentPage, int maxPages, Map<Integer, ItemStack[]> pages, Set<Integer> unreadable) {
}
