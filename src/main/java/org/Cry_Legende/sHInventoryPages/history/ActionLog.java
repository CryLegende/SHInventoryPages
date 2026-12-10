package org.Cry_Legende.sHInventoryPages.history;

import org.Cry_Legende.sHInventoryPages.SHInventoryPages;
import org.Cry_Legende.sHLogs.api.SHLogsAPI;
import org.bukkit.Bukkit;

/** Journal des actions du staff sur les sauvegardes : SHLogs (fichier « sauvegardes »), ou la console sans SHLogs. */
public final class ActionLog {

    private static final String FILE = "sauvegardes";

    private final SHInventoryPages plugin;

    public ActionLog(SHInventoryPages plugin) {
        this.plugin = plugin;
    }

    /** Une ligne « Staff -> action (détails) ». Jamais dans un chemin chaud : une action de staff à la fois. */
    public void write(String staff, String action, String details) {
        String line = staff + " -> " + action + (details == null || details.isBlank() ? "" : " (" + details + ")");
        if (Bukkit.getPluginManager().isPluginEnabled("SHLogs")) {
            SHLogsAPI.log(plugin, FILE, line);
        } else {
            plugin.getLogger().info(FILE + " : " + line);
        }
    }
}
