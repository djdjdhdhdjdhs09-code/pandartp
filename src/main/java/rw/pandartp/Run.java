package rw.pandartp;

import com.destroystokyo.paper.profile.PlayerProfile;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;

import java.time.Duration;

/**
 * One teleport. Countdown (title + seconds), then:
 * - plain worlds (Nether): teleport right away;
 * - animation worlds (Overworld): copper sound, teleport up (ender pearl + anvil sound, title), a short hold, then a fall
 *   where a copy of the player (Mannequin with the player's skin) tumbles forward, and a block-burst landing.
 */
final class Run extends BukkitRunnable {
    private static final String TAG = "pandartp_npc";

    private enum Phase { COUNT, LOADING, UP, HOLD, FALL, DOWN, KNEE }

    private final PandaRTP pl;
    private final Player p;
    private final World world;
    private final ConfigurationSection cfg;
    private final boolean instant;
    private final boolean anim;
    private Phase phase = Phase.COUNT;
    private int ct, ft, kt, lt, ht;
    private float baseYaw;
    private Location start;
    private volatile Location target;
    private volatile boolean failed;
    private boolean started, finished, gravityOff, hidden;
    private String biome = "";
    private Mannequin npc;

    Run(PandaRTP pl, Player p, World world, ConfigurationSection cfg) {
        this.pl = pl;
        this.p = p;
        this.world = world;
        this.cfg = cfg;
        this.instant = p.hasPermission("pandartp.instant");
        this.anim = cfg.getBoolean("animation", false) && !instant;
    }

    /** remove copies that a crash left behind */
    static void cleanup() {
        for (World w : Bukkit.getWorlds()) {
            for (Mannequin m : w.getEntitiesByClass(Mannequin.class)) {
                if (m.getScoreboardTags().contains(TAG)) m.remove();
            }
        }
    }

    private static Component c(String mini) {
        return PandaRTP.MM.deserialize(mini);
    }

    private static String nice(String s) {
        StringBuilder b = new StringBuilder();
        for (String w : s.split(" ")) {
            if (w.isEmpty()) continue;
            if (b.length() > 0) b.append(' ');
            b.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
        }
        return b.toString();
    }

    /** a message from the config with the placeholders filled in */
    private Component fmt(String key, String... extra) {
        String s = pl.msg(key)
                .replace("<panda>", pl.getConfig().getString("panda", ""))
                .replace("<c>", "<" + cfg.getString("color", "#00FF24") + ">")
                .replace("<word>", cfg.getString("word", ""))
                .replace("<biome>", biome);
        for (int i = 0; i + 1 < extra.length; i += 2) s = s.replace(extra[i], extra[i + 1]);
        return c(s);
    }

    void start() {
        start = p.getLocation().clone();
        pl.finder().find(world, cfg.getInt("min", 500), cfg.getInt("max", 5000), cfg.getInt("center-x", 0), cfg.getInt("center-z", 0))
                .thenAccept(loc -> {
                    if (loc == null) {
                        failed = true;
                        return;
                    }
                    biome = nice(loc.getBlock().getBiome().getKey().getKey().replace('_', ' '));
                    target = loc;
                });
        started = true;
        runTaskTimer(pl, 0L, 1L);
    }

    /** true once the player has left the ground for the animation (no damage, no cancel) */
    boolean flying() {
        return phase == Phase.UP || phase == Phase.HOLD || phase == Phase.FALL || phase == Phase.DOWN || phase == Phase.KNEE;
    }

    void stop() {
        if (finished) return;
        finished = true;
        if (started) {
            try {
                cancel();
            } catch (IllegalStateException ignored) {
            }
        }
        cleanupPlayer();
        if (phase == Phase.KNEE || phase == Phase.DOWN) release();
        pl.running.remove(p.getUniqueId());
    }

    /** remove the copy, show the real player again, gravity back */
    private void cleanupPlayer() {
        if (npc != null) {
            npc.remove();
            npc = null;
        }
        if (hidden) {
            p.removePotionEffect(PotionEffectType.INVISIBILITY);
            hidden = false;
        }
        if (gravityOff) {
            p.setGravity(true);
            gravityOff = false;
        }
    }

    /** cancelled before the teleport, with a message */
    void abort(String reasonKey) {
        if (finished || flying()) return;
        stop();
        p.clearTitle();
        p.sendActionBar(Component.empty());
        pl.play(p, "cancel");
        p.showTitle(Title.title(c("<red><bold>CANCELLED"), c("<gray>" + pl.msg(reasonKey)),
                Title.Times.times(Duration.ZERO, Duration.ofMillis(1500), Duration.ofMillis(500))));
    }

    @Override
    public void run() {
        if (finished) return;
        if (!p.isOnline()) {
            stop();
            return;
        }
        switch (phase) {
            case COUNT -> count();
            case LOADING -> loading();
            case HOLD -> hold();
            case FALL -> fall();
            case KNEE -> knee();
            default -> {
                if (++lt > 600) stop();
            }
        }
    }

    private int secs() {
        return instant ? 0 : Math.max(0, pl.getConfig().getInt("countdown-seconds", 3));
    }

    /** every second: title (short) + subtitle with the number + a small progress bar in the action bar */
    private void count() {
        if (failed) {
            abort("no-spot");
            return;
        }
        if (!instant && pl.getConfig().getBoolean("cancel-on-move", false)) {
            Location now = p.getLocation();
            if (now.getWorld() != start.getWorld() || Math.hypot(now.getX() - start.getX(), now.getZ() - start.getZ()) > 0.6) {
                abort("moved");
                return;
            }
        }
        if (ct % 20 == 0) {
            int total = secs(), left = total - ct / 20;
            if (left <= 0) {
                lt = 0;
                phase = Phase.LOADING;
                return;
            }
            int done = total - left + 1;
            String bar = "<c>" + "▰".repeat(done) + "<dark_gray>" + "▱".repeat(total - done);
            p.showTitle(Title.title(fmt("count-title"), fmt("count-sub", "<n>", String.valueOf(left)),
                    Title.Times.times(Duration.ZERO, Duration.ofMillis(1100), Duration.ofMillis(100))));
            p.sendActionBar(c(bar.replace("<c>", "<" + cfg.getString("color", "#00FF24") + ">")));
            pl.play(p, "tick");
        }
        ct++;
    }

    /** the countdown is over: wait (only if needed) until the safe place is found, then go */
    private void loading() {
        if (failed) {
            abort("no-spot");
            return;
        }
        if (target == null) {
            p.sendActionBar(c(pl.msg("loading")));
            if (++lt > 400) abort("no-spot");
            return;
        }
        p.sendActionBar(Component.empty());
        p.clearTitle();
        lt = 0;
        if (anim) up();
        else plain();
    }

    /** Nether (and instant): teleport right away, no animation */
    private void plain() {
        phase = Phase.UP;
        p.teleportAsync(target).thenAccept(ok -> Bukkit.getScheduler().runTask(pl, () -> {
            if (ok && p.isOnline()) {
                pl.playAt(target, "arrive");
                target.getWorld().spawnParticle(Particle.PORTAL, target.clone().add(0, 1, 0), 60, 0.4, 0.8, 0.4, 0.5);
                pl.setCooldown(p);
                pl.protect(p, 3);
            }
            stop();
        }));
    }

    /** copper sound, then teleport the player up above the safe spot */
    private void up() {
        World w = target.getWorld();
        double ceiling = w.getMaxHeight() - 3;
        double y = Math.min(target.getY() + Math.max(10, pl.getConfig().getInt("drop-height", 50)), ceiling);
        Location hi = target.clone();
        hi.setY(y);
        baseYaw = p.getLocation().getYaw();
        hi.setYaw(baseYaw);
        hi.setPitch(25f);
        phase = Phase.UP;
        p.setFallDistance(0f);
        pl.playAt(p.getLocation(), "launch");
        pl.playAt(p.getLocation(), "launch2");
        p.teleportAsync(hi).thenAccept(ok -> Bukkit.getScheduler().runTask(pl, () -> {
            if (!ok || !p.isOnline()) {
                stop();
                return;
            }
            arriveSky(hi);
        }));
    }

    /** in the sky: ender pearl + anvil sound, title, the player hangs still for a moment, a copy of the player appears */
    private void arriveSky(Location hi) {
        pl.playAt(hi, "pearl");
        pl.playAt(hi, "pearl2");
        pl.playAt(hi, "anvil");
        hi.getWorld().spawnParticle(Particle.PORTAL, hi.clone().add(0, 1, 0), 80, 0.4, 0.8, 0.4, 0.6);
        p.showTitle(Title.title(fmt("sky-title"), fmt("sky-sub"),
                Title.Times.times(Duration.ofMillis(100), Duration.ofMillis(1100), Duration.ofMillis(300))));
        pl.setCooldown(p);
        p.setGravity(false);
        gravityOff = true;
        p.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
        spawnNpc(hi);
        ht = 0;
        ft = 0;
        phase = Phase.HOLD;
    }

    /** a Mannequin with the player's skin and armor; the real player turns invisible while it tumbles */
    private void spawnNpc(Location at) {
        if (!pl.getConfig().getBoolean("npc", true)) return;
        try {
            PlayerProfile profile = p.getPlayerProfile();
            npc = at.getWorld().spawn(at, Mannequin.class, m -> {
                m.setProfile(ResolvableProfile.resolvableProfile(profile));
                m.setDescription(null);
                m.setImmovable(true);
                m.setGravity(false);
                m.setInvulnerable(true);
                m.setSilent(true);
                m.setPersistent(false);
                m.addScoreboardTag(TAG);
                if (m.getEquipment() != null) {
                    m.getEquipment().setArmorContents(p.getInventory().getArmorContents());
                    m.getEquipment().setItemInMainHand(p.getInventory().getItemInMainHand());
                }
                if (Mannequin.validPoses().contains(Pose.FALL_FLYING)) m.setPose(Pose.FALL_FLYING, true);
            });
            p.addPotionEffect(new PotionEffect(PotionEffectType.INVISIBILITY, 20 * 30, 0, false, false, false));
            hidden = true;
        } catch (RuntimeException ex) {
            pl.getLogger().warning("Could not make the player copy: " + ex.getMessage());
            npc = null;
        }
    }

    private void follow(float yaw, float pitch) {
        if (npc == null || !npc.isValid()) return;
        Location l = p.getLocation();
        double off = pl.getConfig().getDouble("npc-offset", 0.0);
        if (off != 0) {
            double a = Math.toRadians(baseYaw);
            l.add(-Math.sin(a) * off, 0, Math.cos(a) * off);
        }
        l.setYaw(yaw);
        l.setPitch(pitch);
        npc.teleport(l);
    }

    /** the player hangs in the air for a moment, then starts to fall */
    private void hold() {
        ht++;
        p.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
        p.setFallDistance(0f);
        follow(baseYaw, -90f);
        if (ht >= Math.max(1, pl.getConfig().getInt("hold-ticks", 24))) {
            p.setGravity(true);
            gravityOff = false;
            phase = Phase.FALL;
        }
    }

    /** every tick while falling: the copy spins and tumbles forward, wind sound, camera looks down */
    private void fall() {
        ft++;
        p.setFallDistance(0f);
        double alt = p.getY() - target.getY();
        if (alt <= 3.0 || ft > 600) {
            down();
            return;
        }
        double spin = pl.getConfig().getDouble("spin-yaw", 14.0), flip = pl.getConfig().getDouble("flip-speed", 0.35);
        float pitch = flip <= 0 ? -60f : (float) (-90.0 * Math.cos(ft * flip));
        follow((float) (baseYaw + ft * spin), pitch);
        p.setRotation((float) (baseYaw + ft * pl.getConfig().getDouble("camera-spin", 4.0)), 55f);
        if (ft % 3 == 0) pl.play(p, "fall");
        p.getWorld().spawnParticle(Particle.CLOUD, p.getLocation().add(0, 1, 0), 2, 0.3, 0.4, 0.3, 0.0);
    }

    /** close to the ground: put the player exactly on the spot, then the burst landing */
    private void down() {
        phase = Phase.DOWN;
        Location g = target.clone();
        g.setYaw(p.getLocation().getYaw());
        g.setPitch(40f);
        p.setFallDistance(0f);
        p.teleportAsync(g).thenAccept(ok -> Bukkit.getScheduler().runTask(pl, () -> {
            if (!p.isOnline()) {
                stop();
                return;
            }
            impact();
        }));
    }

    /** the landing: the copy disappears, the block under the player bursts (looks only, nothing is broken), crouch */
    private void impact() {
        int knee = Math.max(5, pl.getConfig().getInt("knee-ticks", 20));
        cleanupPlayer();
        phase = Phase.KNEE;
        kt = 0;
        pl.protect(p, pl.getConfig().getInt("protect-seconds", 5));
        p.setPose(Pose.SNEAKING, true);
        p.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, knee + 10, 9, false, false, false));
        p.addPotionEffect(new PotionEffect(PotionEffectType.JUMP_BOOST, knee + 10, 128, false, false, false));
        Location base = target.clone();
        BlockData bd = base.clone().add(0, -1, 0).getBlock().getBlockData();
        if (bd.getMaterial().isAir()) bd = Material.DIRT.createBlockData();
        World w = base.getWorld();
        pl.playAt(base, "land");
        pl.playAt(base, "land2");
        w.playSound(base, bd.getSoundGroup().getBreakSound(), 1.5f, 0.7f);
        w.playSound(base, bd.getSoundGroup().getBreakSound(), 1.5f, 1.1f);
        w.spawnParticle(Particle.BLOCK, base.clone().add(0, 0.3, 0), 160, 0.6, 0.2, 0.6, 0.45, bd);
        for (double r = 1.0; r <= 3.0; r += 1.0) {
            for (int deg = 0; deg < 360; deg += 20) {
                double a = Math.toRadians(deg);
                w.spawnParticle(Particle.BLOCK, base.getX() + Math.cos(a) * r, base.getY() + 0.1, base.getZ() + Math.sin(a) * r,
                        4, 0.1, 0.15, 0.1, 0.25, bd);
            }
        }
        w.spawnParticle(Particle.POOF, base.clone().add(0, 0.3, 0), 25, 1.0, 0.1, 1.0, 0.08);
        w.spawnParticle(Particle.CLOUD, base.clone().add(0, 0.2, 0), 20, 1.2, 0.1, 1.2, 0.02);
        p.showTitle(Title.title(fmt("land-title"),
                fmt("land-sub", "<x>", String.valueOf(base.getBlockX()), "<z>", String.valueOf(base.getBlockZ())),
                Title.Times.times(Duration.ofMillis(100), Duration.ofMillis(2200), Duration.ofMillis(600))));
    }

    private void knee() {
        kt++;
        if (kt == 3) p.setRotation(p.getLocation().getYaw(), 20f);
        if (kt >= Math.max(5, pl.getConfig().getInt("knee-ticks", 20))) stop();
    }

    /** stand up again */
    private void release() {
        p.setPose(Pose.STANDING, false);
        p.removePotionEffect(PotionEffectType.SLOWNESS);
        p.removePotionEffect(PotionEffectType.JUMP_BOOST);
    }
                                     }
