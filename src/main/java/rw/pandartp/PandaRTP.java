package rw.pandartp;

import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class PandaRTP extends JavaPlugin implements CommandExecutor, TabCompleter, Listener {
    static final MiniMessage MM = MiniMessage.miniMessage();
    final Map<UUID, Run> running = new HashMap<>();
    final Map<UUID, Cine> cines = new HashMap<>();
    private final Map<UUID, Long> cooldown = new HashMap<>();
    private final Map<UUID, Long> safeUntil = new HashMap<>();
    private Gui gui;
    private Finder finder;

    Finder finder() {
        return finder;
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Run.cleanup();
        Cine.cleanup();
        finder = new Finder(this);
        gui = new Gui(this);
        getServer().getPluginManager().registerEvents(this, this);
        getCommand("rtp").setExecutor(this);
        getCommand("rtp").setTabCompleter(this);
    }

    @Override
    public void onDisable() {
        for (Run r : new ArrayList<>(running.values())) r.stop();
        for (Cine c : new ArrayList<>(cines.values())) c.stop(true);
    }

    String msg(String key) {
        return getConfig().getString("messages." + key, key);
    }

    void say(Player p, String key) {
        p.sendMessage(MM.deserialize(msg("prefix") + msg(key)));
    }

    /** keys of the enabled worlds from the config */
    List<String> keys() {
        List<String> out = new ArrayList<>();
        ConfigurationSection ws = getConfig().getConfigurationSection("worlds");
        if (ws == null) return out;
        for (String k : ws.getKeys(false)) {
            if (ws.getBoolean(k + ".enabled", true)) out.add(k);
        }
        return out;
    }

    long cooldownLeft(Player p) {
        if (p.hasPermission("pandartp.bypass")) return 0;
        Long until = cooldown.get(p.getUniqueId());
        if (until == null) return 0;
        return Math.max(0, (until - System.currentTimeMillis() + 999) / 1000);
    }

    void setCooldown(Player p) {
        int s = getConfig().getInt("cooldown-seconds", 60);
        if (s > 0) cooldown.put(p.getUniqueId(), System.currentTimeMillis() + s * 1000L);
    }

    private String[] sound(String key) {
        String name = getConfig().getString("sounds." + key + ".name", "");
        return name == null || name.isBlank() ? null : new String[]{name};
    }

    /** a sound from the config (sounds.<key>), heard only by this player */
    void play(Player p, String key) {
        String[] n = sound(key);
        if (n == null) return;
        p.playSound(p.getLocation(), n[0], (float) getConfig().getDouble("sounds." + key + ".volume", 1.0),
                (float) getConfig().getDouble("sounds." + key + ".pitch", 1.0));
    }

    /** a sound from the config, heard by everybody near that place */
    void playAt(Location l, String key) {
        String[] n = sound(key);
        if (n == null) return;
        l.getWorld().playSound(l, n[0], (float) getConfig().getDouble("sounds." + key + ".volume", 1.0),
                (float) getConfig().getDouble("sounds." + key + ".pitch", 1.0));
    }

    /** no fall damage for a few seconds after the sky drop */
    void protect(Player p, int s) {
        if (s > 0) safeUntil.put(p.getUniqueId(), System.currentTimeMillis() + s * 1000L);
    }

    void start(Player p, String key) {
        if (!p.hasPermission("pandartp.use")) {
            say(p, "no-permission");
            return;
        }
        ConfigurationSection s = getConfig().getConfigurationSection("worlds." + key);
        if (s == null || !s.getBoolean("enabled", true)) {
            say(p, "unknown");
            return;
        }
        World w = Bukkit.getWorld(s.getString("world", ""));
        if (w == null) {
            say(p, "no-world");
            return;
        }
        if (running.containsKey(p.getUniqueId()) || cines.containsKey(p.getUniqueId())) {
            say(p, "busy");
            return;
        }
        long left = cooldownLeft(p);
        if (left > 0) {
            p.sendMessage(MM.deserialize(msg("prefix") + msg("cooldown").replace("<n>", String.valueOf(left))));
            return;
        }
        if (s.getBoolean("animation", false) && !p.hasPermission("pandartp.instant")
                && getConfig().getBoolean("cinematic.enabled", true) && Cine.supported(this)) {
            Cine c = new Cine(this, p, w, s);
            cines.put(p.getUniqueId(), c);
            c.start();
            return;
        }
        Run r = new Run(this, p, w, s);
        running.put(p.getUniqueId(), r);
        r.start();
    }

    @EventHandler
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        if (cines.containsKey(p.getUniqueId())) {
            e.setCancelled(true);
            return;
        }
        Run r = running.get(p.getUniqueId());
        if (r != null && r.flying()) {
            e.setCancelled(true);
            return;
        }
        Long until = safeUntil.get(p.getUniqueId());
        if (until != null && until > System.currentTimeMillis() && e.getCause() == EntityDamageEvent.DamageCause.FALL) {
            e.setCancelled(true);
            return;
        }
        if (r != null && getConfig().getBoolean("cancel-on-damage", true)) r.abort("damaged");
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Run r = running.get(e.getPlayer().getUniqueId());
        if (r != null) r.stop();
        Cine c = cines.get(e.getPlayer().getUniqueId());
        if (c != null) c.stop(false);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Cine c = cines.get(e.getEntity().getUniqueId());
        if (c != null) c.stop(true);
    }

    /** sneak = cancel before the clouds, skip during the descent */
    @EventHandler
    public void onSneak(PlayerToggleSneakEvent e) {
        Cine c = cines.get(e.getPlayer().getUniqueId());
        if (c != null && e.isSneaking()) c.onSneak();
    }

    /** the player is frozen during the cinematic (turning the head is fine, our own teleports are fine) */
    @EventHandler
    public void onMove(PlayerMoveEvent e) {
        if (e instanceof PlayerTeleportEvent) return;
        if (!cines.containsKey(e.getPlayer().getUniqueId()) || e.getTo() == null) return;
        Location f = e.getFrom(), t = e.getTo();
        if (f.getX() != t.getX() || f.getY() != t.getY() || f.getZ() != t.getZ()) {
            Location b = f.clone();
            b.setYaw(t.getYaw());
            b.setPitch(t.getPitch());
            e.setTo(b);
        }
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (cines.containsKey(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @Override
    public boolean onCommand(CommandSender s, Command c, String l, String[] a) {
        if (a.length > 0 && a[0].equalsIgnoreCase("reload")) {
            if (!s.hasPermission("pandartp.admin")) return true;
            reloadConfig();
            s.sendMessage(MM.deserialize(msg("prefix") + msg("reloaded")));
            return true;
        }
        if (!(s instanceof Player p)) {
            s.sendMessage("Players only.");
            return true;
        }
        if (a.length == 0) {
            gui.open(p);
        } else {
            start(p, a[0].toLowerCase());
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) {
            for (String k : keys()) if (k.startsWith(a[0].toLowerCase())) out.add(k);
        }
        return out;
    }
}
