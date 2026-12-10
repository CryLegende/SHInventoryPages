package org.Cry_Legende.sHInventoryPages.history;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import org.Cry_Legende.sHInventoryPages.SHInventoryPages;
import org.Cry_Legende.sHInventoryPages.config.ConfigManager;
import org.Cry_Legende.sHInventoryPages.util.MessageUtil;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Confirmation d'une restauration : un dialogue natif (clients 1.21.6 et plus) qui rappelle ce qui sera remplacé et
 * demande une courte justification, obligatoire. Elle est écrite au journal avec le nom du staff. Rien n'est rendu
 * tant que le staff n'a pas cliqué sur le bouton de confirmation, et la saisie est relue sur le thread principal.
 */
public final class RestoreDialog {

    private static final String INPUT = "justification";
    private static final int WIDTH = 250;
    private static final int BUTTON_WIDTH = 120;

    private final SHInventoryPages plugin;
    private final ConfigManager config;

    public RestoreDialog(SHInventoryPages plugin) {
        this.plugin = plugin;
        this.config = plugin.getConfigManager();
    }

    /** Suite d'une confirmation : justification déjà nettoyée et non vide. */
    @FunctionalInterface
    public interface Confirmed {
        void run(Player staff, String justification);
    }

    /**
     * Ferme le menu et ouvre le dialogue. Faux si le client ne le reçoit pas : rien n'est alors ouvert ni fermé.
     *
     * @param title, bodyLines textes déjà remplacés (codes &amp;)
     * @param error     ligne d'erreur affichée au-dessus du champ (justification manquante), ou null
     * @param back      appelé si le staff annule (ou Échap)
     */
    public boolean open(Player staff, String title, List<String> bodyLines, String error, Confirmed confirmed, Runnable back) {
        if (!plugin.getPageNameDialog().supports(staff)) return false;
        try {
            UUID uuid = staff.getUniqueId();
            ClickCallback.Options once = ClickCallback.Options.builder().uses(1).lifetime(Duration.ofMinutes(5)).build();
            List<DialogBody> body = new ArrayList<>();
            body.add(DialogBody.plainMessage(MessageUtil.itemText(title), WIDTH));
            for (String line : bodyLines) body.add(DialogBody.plainMessage(MessageUtil.itemText(line), WIDTH));
            if (error != null) body.add(DialogBody.plainMessage(MessageUtil.itemText(error), WIDTH));
            DialogInput input = DialogInput.text(INPUT, MessageUtil.itemText(config.getRawMessage("sv_dialog_field")))
                .width(WIDTH)
                .maxLength(config.getHistoryJustificationMax())
                .initial("")
                .build();
            ActionButton confirm = ActionButton.builder(MessageUtil.itemText(config.getRawMessage("sv_dialog_confirm")))
                .width(BUTTON_WIDTH)
                .action(DialogAction.customClick((response, audience) -> onMainThread(uuid,
                    online -> confirmed.run(online, clean(response.getText(INPUT)))), once))
                .build();
            // Échap lance aussi ce bouton : retour au menu, rien n'est rendu
            ActionButton cancel = ActionButton.builder(MessageUtil.itemText(config.getRawMessage("sv_dialog_cancel")))
                .width(BUTTON_WIDTH)
                .action(DialogAction.customClick((response, audience) -> onMainThread(uuid, online -> back.run()), once))
                .build();
            DialogBase base = DialogBase.builder(Component.empty())
                .canCloseWithEscape(true)
                .afterAction(DialogBase.DialogAfterAction.CLOSE)
                .body(body)
                .inputs(List.of(input))
                .build();
            Dialog dialog = Dialog.create(factory -> factory.empty().base(base).type(DialogType.confirmation(confirm, cancel)));
            staff.closeInventory();
            plugin.getDialogBlindness().show(staff, dialog);
            return true;
        } catch (RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.WARNING, "Dialogue de restauration impossible pour " + staff.getName(), e);
            return false;
        }
    }

    /** Une ligne de texte simple : sans caractère de contrôle ni code de mise en forme, sur une seule ligne du journal. */
    static String clean(String typed) {
        if (typed == null) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < typed.length(); i++) {
            char c = typed.charAt(i);
            if (c == '§') {
                i++; // le code qui suit part avec lui
                continue;
            }
            if (Character.isISOControl(c)) continue;
            out.append(c);
        }
        return out.toString().strip();
    }

    private void onMainThread(UUID uuid, Consumer<Player> action) {
        if (!plugin.isEnabled()) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player online = Bukkit.getPlayer(uuid);
            if (online != null) action.accept(online);
        });
    }
}
