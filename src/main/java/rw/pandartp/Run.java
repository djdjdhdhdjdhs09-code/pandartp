package rw.pandartp;

import com.destroystokyo.paper.profile.PlayerProfile;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.FireworkEffect;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Firework;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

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
    private double fallStart = 1;
    private final boolean fx;
    private final Color col;
    private final List<Wave> waves = new ArrayList<>();

    /** an expanding ring on the ground (a shockwave) */
    private static final class Wave {
        final Location c;
        final Color col;
        final int life;
        final double maxR;
        final BlockData bd;
        int delay;
        int age;

        Wave(Location c, Color col, int life, double maxR, int delay, BlockData bd) {
            this.c = c;
            this.col = col;
            this.life = life;
            this.maxR = maxR;
            this.delay = delay;
            this.bd = bd;
        }
    }

    Run(PandaRTP pl, Player p, World world, ConfigurationSection cfg) {
        this.pl = pl;
        this.p = p;
        this.world = world;
        this.cfg = cfg;
        this.instant = p.hasPermission("pandartp.instant");
        this.anim = cfg.getBoolean("animation", false) && !instant;
        this.fx = pl.getConfig().getBoolean("effects.particles", true);
        this.col = parseColor(cfg.getString("color", "#00FF24"));
    }

    private static Color parseColor(String hex) {
        try {
            return Color.fromRGB(Integer.parseInt(hex.replace("#", ""), 16));
        } catch (RuntimeException e) {
            return Color.fromRGB(0x00FF24);
        }
    }

    /** play a configured sound to the player with the pitch multiplied */
    private void playMul(String key, float mul) {
        String name = pl.getConfig().getString("sounds." + key + ".name", "");
        if (name == null || name.isBlank()) return;
        float pitch = (float) Math.max(0.5, Math.min(2.0, pl.getConfig().getDouble("sounds." + key + ".pitch", 1.0) * mul));
        p.playSound(p.getLocation(), name, (float) pl.getConfig().getDouble("sounds." + key + ".volume", 1.0), pitch);
    }

    private void dust(World w, double x, double y, double z, Color c, float size) {
        w.spawnParticle(Particle.DUST, x, y, z, 1, 0, 0, 0, 0, new Particle.DustOptions(c, size));
    }

    private void addWave(Location c, int life, double maxR, int delay, BlockData bd) {
        if (fx) waves.add(new Wave(c.clone(), col, life, maxR, delay, bd));
    }

    /** draws every shockwave one step further */
    private void tickWaves() {
        if (waves.isEmpty()) return;
        for (java.util.Iterator<Wave> it = waves.iterator(); it.hasNext(); ) {
            Wave v = it.next();
            if (v.delay > 0) {
                v.delay--;
                continue;
            }
            v.age++;
            if (v.age > v.life) {
                it.remove();
                continue;
            }
            double t = (double) v.age / v.life;
            double r = 0.4 + (1 - (1 - t) * (1 - t)) * v.maxR;      // fast at first, slows down
            int n = (int) Math.min(70, Math.max(12, r * 12));
            World w = v.c.getWorld();
            float size = (float) (1.5 - t);
            for (int i = 0; i < n; i++) {
                double a = i * Math.PI * 2 / n;
                double x = v.c.getX() + Math.cos(a) * r, z = v.c.getZ() + Math.sin(a) * r;
                dust(w, x, v.c.getY() + 0.15, z, i % 3 == 0 ? Color.WHITE : v.col, Math.max(0.5f, size));
                if (v.bd != null && i % 3 == 0) {
                    w.spawnParticle(Particle.BLOCK, x, v.c.getY() + 0.2, z, 1, 0.05, 0.05, 0.05, 0.12 * (1 - t), v.bd);
                }
            }
        }
    }

    /** countdown: two glowing arms spin up around the player, a rune ring turns on the ground, sparks rise */
    private void aura(int t) {
        if (!fx) return;
        World w = p.getWorld();
        Location b = p.getLocation();
        int total = Math.max(1, secs() * 20);
        double prog = Math.min(1.0, (double) t / total);
        double r = 1.1 - 0.35 * prog;
        double ang = t * 0.45;
        for (int arm = 0; arm < 2; arm++) {
            double a = ang + arm * Math.PI;
            double h = (t * 0.07 + arm * 1.1) % 2.2;
            dust(w, b.getX() + Math.cos(a) * r, b.getY() + h, b.getZ() + Math.sin(a) * r, col, 1.2f);
            dust(w, b.getX() + Math.cos(a + 0.35) * r, b.getY() + h - 0.15, b.getZ() + Math.sin(a + 0.35) * r, Color.WHITE, 0.7f);
        }
        for (int i = 0; i < 8; i++) {
            double a = -ang * 0.5 + i * Math.PI / 4;
            dust(w, b.getX() + Math.cos(a) * 1.6, b.getY() + 0.1, b.getZ() + Math.sin(a) * 1.6, col, 0.9f);
        }
        if (t % 3 == 0) w.spawnParticle(Particle.END_ROD, b.getX(), b.getY() + 0.1, b.getZ(), 0, 0, 1, 0, 0.06 + 0.18 * prog);
    }

    /** a light pillar from the ground into the sky */
    private void beam(Location from) {
        if (!fx) return;
        World w = from.getWorld();
        for (double y = 0; y < 60; y += 0.6) {
            w.spawnParticle(Particle.END_ROD, from.getX(), from.getY() + y, from.getZ(), 1, 0.06, 0.06, 0.06, 0.0);
            if (((int) (y / 0.6)) % 2 == 0) dust(w, from.getX(), from.getY() + y, from.getZ(), col, 1.6f);
        }
    }

    /** shown only to the player: a ring on the ground that shrinks as the ground comes closer, plus a thin pillar */
    private void marker(double alt) {
        if (!fx || target == null) return;
        double k = Math.max(0.0, Math.min(1.0, alt / Math.max(1.0, fallStart)));
        double r = 1.1 + 2.2 * k;
        double rot = ft * 0.12;
        for (int i = 0; i < 18; i++) {
            double a = rot + i * Math.PI * 2 / 18;
            p.spawnParticle(Particle.DUST, target.getX() + Math.cos(a) * r, target.getY() + 0.1, target.getZ() + Math.sin(a) * r,
                    1, 0, 0, 0, 0, new Particle.DustOptions(i % 3 == 0 ? Color.WHITE : col, 1.1f));
        }
        for (double y = 0.2; y < 3.5; y += 0.5) {
            p.spawnParticle(Particle.END_ROD, target.getX(), target.getY() + y, target.getZ(), 1, 0.03, 0.03, 0.03, 0.0);
        }
    }

    /** a firework burst in the world color (only for show) */
    private void burst(Location at) {
        if (!pl.getConfig().getBoolean("effects.firework", true)) return;
        try {
            Firework fw = at.getWorld().spawn(at.clone().add(0, 0.5, 0), Firework.class);
            org.bukkit.inventory.meta.FireworkMeta m = fw.getFireworkMeta();
            m.addEffect(FireworkEffect.builder().with(FireworkEffect.Type.BURST).withColor(col, Color.WHITE)
                    .withFade(col).trail(true).flicker(true).build());
            fw.setFireworkMeta(m);
            fw.detonate();
        } catch (RuntimeException ignored) {
        }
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
        tickWaves();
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
