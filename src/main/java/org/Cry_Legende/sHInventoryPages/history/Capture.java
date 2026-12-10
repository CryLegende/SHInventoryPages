package org.Cry_Legende.sHInventoryPages.history;

import org.bukkit.inventory.ItemStack;

import java.util.Map;
import java.util.UUID;

/**
 * Ce qu'un joueur porte à un instant, lu sur son fil (objets déjà clonés) et encodé plus tard sur le fil de
 * l'historique. {@code armor}, {@code ender} : null si non lus.
 */
public record Capture(UUID uuid, long created, PageHistory.Reason reason, int currentPage, int maxPages,
                      Map<Integer, ItemStack[]> pages, ItemStack[] armor, ItemStack offHand, ItemStack[] ender,
                      SnapshotData.Extras extras) {
}
