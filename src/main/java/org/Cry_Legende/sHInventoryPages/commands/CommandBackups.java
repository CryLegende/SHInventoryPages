package org.Cry_Legende.sHInventoryPages.commands;

import org.Cry_Legende.sHInventoryPages.SHInventoryPages;
import org.Cry_Legende.sHInventoryPages.config.ConfigManager;
import org.Cry_Legende.sHInventoryPages.util.MessageUtil;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;

/**
 * /sauvegardes &lt;joueur&gt; (alias /irp, /inventaires) : les sauvegardes d'un joueur (shinventorypages.history), à regarder
 * et à rendre (shinventorypages.history.restore). /sauvegardes sauver &lt;joueur&gt; en fait une de plus, à la main.
 */
public final class CommandBackups implements CommandExecutor, TabCompleter {

    private static final String SAVE = "sauver";

    private final SHInventoryPages plugin;
    private final ConfigManager config;

    public CommandBackups(SHInventoryPages plugin) {
        this.plugin = plugin;
        this.config = plugin.getConfigManager();
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("shinventorypages.history")) {
            MessageUtil.sendMessage(sender, config.getMessage("no_permission_command"));
            return true;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase(SAVE)) {
            plugin.getHistoryMenus().saveNow(sender, args[1]);
        } else if (args.length == 1) {
            plugin.getHistoryMenus().openFor(sender, args[0]);
        } else {
            MessageUtil.sendMessage(sender, config.getMessage("sv_usage", "%label%", label));
        }
        return true;
    }

    /** Noms des joueurs connectés (le serveur complète), et « sauver » pour qui peut rendre. */
    @Nullable
    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, @NotNull String[] args) {
        if (!sender.hasPermission("shinventorypages.history")) return List.of();
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            if (sender.hasPermission("shinventorypages.history.restore") && SAVE.startsWith(prefix)) {
                List<String> names = new java.util.ArrayList<>(plugin.getServer().getOnlinePlayers().stream().map(p -> p.getName())
                    .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(prefix)).toList());
                names.add(SAVE);
                return names;
            }
            return null;
        }
        return args.length == 2 && args[0].equalsIgnoreCase(SAVE) ? null : List.of();
    }
}
