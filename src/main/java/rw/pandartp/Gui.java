package rw.pandartp;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;

/** The /rtp menu: a Dialog screen (same kind as the login screen) with one block-picture button per place. */
final class Gui {
    private static final ClickCallback.Options ONCE = ClickCallback.Options.builder().uses(1).build();
    private final PandaRTP pl;

    Gui(PandaRTP pl) {
        this.pl = pl;
    }

    private static Component c(String mini) {
        return PandaRTP.MM.deserialize(mini);
    }

    void open(Player p) {
        List<ActionButton> acts = new ArrayList<>();
        for (String key : pl.keys()) {
            ConfigurationSection s = pl.getConfig().getConfigurationSection("worlds." + key);
            World w = s == null ? null : Bukkit.getWorld(s.getString("world", ""));
            if (w == null) continue;
            Component label = c(s.getString("button", key));
            Component tip = c("<gray>Distance: <white>" + s.getInt("min", 500) + " - " + s.getInt("max", 5000)
                    + " blocks<newline><gray>Players there: <white>" + w.getPlayers().size());
            acts.add(ActionButton.create(label, tip, 200,
                    DialogAction.customClick((view, audience) -> Bukkit.getScheduler().runTask(pl, () -> pl.start(p, key)), ONCE)));
        }
        if (acts.isEmpty()) {
            pl.say(p, "no-world");
            return;
        }
        List<DialogBody> body = new ArrayList<>();
        body.add(DialogBody.plainMessage(c(pl.msg("menu-text"))));
        long left = pl.cooldownLeft(p);
        if (left > 0) body.add(DialogBody.plainMessage(c("<red>Cooldown: <white>" + left + "s")));
        ActionButton close = ActionButton.create(c("<gray>Close"), null, 200, null);
        p.showDialog(Dialog.create(f -> f.empty()
                .base(DialogBase.builder(c(pl.msg("menu-title"))).canCloseWithEscape(true).body(body).build())
                .type(DialogType.multiAction(acts, close, 1))));
    }
}
