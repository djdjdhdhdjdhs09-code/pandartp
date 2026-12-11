package rw.pandartp;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;

import java.time.Duration;

/**
 * One teleport. Countdown with a big title and the seconds in front of the screen, then:
 * - plain worlds (Nether): teleport right away;
 * - animation worlds (Overworld): teleport up into the sky with a copper sound, fall down with wind while spinning and
 *   flipping, then land on one knee (hero landing) with block particles.
 */
final class Run extends BukkitRunnable {
    private enum Phase { COUNT, LOADING, UP, FALL, DOWN, KNEE }

    private final PandaRTP pl;
    private final Player p;
    private final World world;
    private final ConfigurationSection cfg;
    private final boolean instant;
    private final boolean anim;
    private Phase phase = Phase.COUNT;
    private int ct, ft, kt, lt;
    private float baseYaw;
    private Location start;
    private volatile Location target;
    private volatile boolean failed;
    private boolean started, finished;

    Run(PandaRTP pl, Player p, World world, ConfigurationSection cfg) {
        this.pl = pl;
        this.p = p;
        this.world = world;
        this.cfg = cfg;
        this.instant = p.hasPermission("pandartp.instant");
        this.anim = cfg.getBoolean("animation", false) && !instant;
    }

    private static Component c(String mini) {
        return PandaRTP.MM.deserialize(mini);
    }

    void start() {
        start = p.getLocation().clone();
        pl.finder().find(world, cfg.getInt("min", 500), cfg.getInt("max", 5000), cfg.getInt("center-x", 0), cfg.getInt("center-z", 0))
                .thenAccept(loc -> {
                    if (loc == null) failed = true;
                    else target = loc;
                });
        started = true;
        runTaskTimer(pl, 0L, 1L);
    }

    /** true once the player has left the ground for the animation (no damage, no cancel) */
    boolean flying() {
        return phase == Phase.UP || phase == Phase.FALL || phase == Phase.DOWN || phase == Phase.KNEE;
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
        if (phase == Phase.KNEE || phase == Phase.DOWN) release();
        pl.running.remove(p.getUniqueId());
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

    /** every second: the big title with the seconds in front of the screen */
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
            int left = secs() - ct / 20;
            if (left <= 0) {
                lt = 0;
                phase = Phase.LOADING;
                return;
            }
            p.showTitle(Title.title(c(cfg.getString("title", "")), c(pl.msg("second").replace("<n>", String.valueOf(left))),
                    Title.Times.times(Duration.ZERO, Duration.ofMillis(1100), Duration.ofMillis(100))));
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

    /** teleport the player high above the safe spot with the copper sound */
    private void up() {
        World w = target.getWorld();
        double ceiling = w.getMaxHeight() - 3;
        double y = Math.min(target.getY() + Math.max(20, pl.getConfig().getInt("drop-height", 200)), ceiling);
        Location hi = target.clone();
        hi.setY(y);
        baseYaw = p.getLocation().getYaw();
        hi.setYaw(baseYaw);
        hi.setPitch(0f);
        phase = Phase.UP;
        p.setFallDistance(0f);
        p.teleportAsync(hi).thenAccept(ok -> Bukkit.getScheduler().runTask(pl, () -> {
            if (!ok || !p.isOnline()) {
                stop();
                return;
            }
            pl.playAt(hi, "launch");
            pl.playAt(hi, "launch2");
            w.spawnParticle(Particle.END_ROD, hi.clone().add(0, 1, 0), 40, 0.4, 0.8, 0.4, 0.15);
            pl.setCooldown(p);
            ft = 0;
            phase = Phase.FALL;
        }));
    }

    /** every tick while falling: spin sideways, flip backward/forward, wind sound */
    private void fall() {
        ft++;
        p.setFallDistance(0f);
        double alt = p.getY() - target.getY();
        if (alt <= 3.0 || ft > 600) {
            down();
            return;
        }
        double spin = pl.getConfig().getDouble("spin-yaw", 18.0), flip = pl.getConfig().getDouble("flip-speed", 0.32);
        float yaw = (float) (baseYaw + ft * spin);
        float pitch = flip <= 0 ? 60f : (float) (80.0 * Math.sin(ft * flip));
        p.setRotation(yaw, pitch);
        if (ft % 3 == 0) pl.play(p, "fall");
        p.getWorld().spawnParticle(Particle.CLOUD, p.getLocation().add(0, 1, 0), 2, 0.3, 0.4, 0.3, 0.0);
    }

    /** close to the ground: put the player exactly on the spot, then the knee landing */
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

    /** the hero landing: crouch pose, slowed, heavy sound, block particles in a ring */
    private void impact() {
        int knee = Math.max(5, pl.getConfig().getInt("knee-ticks", 22));
        phase = Phase.KNEE;
        kt = 0;
        pl.protect(p, pl.getConfig().getInt("protect-seconds", 5));
        p.setPose(Pose.SNEAKING, true);
        p.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, knee + 10, 9, false, false, false));
        p.addPotionEffect(new PotionEffect(PotionEffectType.JUMP_BOOST, knee + 10, 128, false, false, false));
        pl.playAt(target, "land");
        Location base = target.clone();
        BlockData bd = base.clone().add(0, -1, 0).getBlock().getBlockData();
        if (bd.getMaterial().isAir()) bd = org.bukkit.Material.DIRT.createBlockData();
        World w = base.getWorld();
        w.spawnParticle(Particle.BLOCK, base.clone().add(0, 0.2, 0), 60, 0.5, 0.1, 0.5, 0.1, bd);
        for (double r = 1.0; r <= 3.0; r += 1.0) {
            for (int deg = 0; deg < 360; deg += 20) {
                double a = Math.toRadians(deg);
                w.spawnParticle(Particle.BLOCK, base.getX() + Math.cos(a) * r, base.getY() + 0.1, base.getZ() + Math.sin(a) * r,
                        3, 0.1, 0.1, 0.1, 0.05, bd);
            }
        }
        w.spawnParticle(Particle.CLOUD, base.clone().add(0, 0.2, 0), 25, 1.2, 0.1, 1.2, 0.02);
    }

    private void knee() {
        kt++;
        if (kt == 3) p.setRotation(p.getLocation().getYaw(), 20f);
        if (kt >= Math.max(5, pl.getConfig().getInt("knee-ticks", 22))) stop();
    }

    /** stand up again */
    private void release() {
        p.setPose(Pose.STANDING, false);
        p.removePotionEffect(PotionEffectType.SLOWNESS);
        p.removePotionEffect(PotionEffectType.JUMP_BOOST);
    }
        }
