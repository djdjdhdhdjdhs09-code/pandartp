package rw.pandartp;

import com.destroystokyo.paper.profile.PlayerProfile;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.bossbar.BossBar;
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
import org.bukkit.entity.Display;
import org.bukkit.entity.Firework;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.FireworkEffectMeta;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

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
    private BossBar bar;
    private final List<ItemDisplay> eyeEnts = new ArrayList<>();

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
            for (ItemDisplay d : w.getEntitiesByClass(ItemDisplay.class)) {
                if (d.getScoreboardTags().contains(TAG)) d.remove();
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
        return fmtd(key, key, extra);
    }

    /** same, with a built-in text used when the config has no such message */
    private Component fmtd(String key, String def, String... extra) {
        String s = pl.getConfig().getString("messages." + key, def)
                .replace("<panda>", pl.getConfig().getString("panda", ""))
                .replace("<c>", "<" + cfg.getString("color", "#00FF24") + ">")
                .replace("<word>", cfg.getString("word", ""))
                .replace("<biome>", biome);
        for (int i = 0; i + 1 < extra.length; i += 2) s = s.replace(extra[i], extra[i + 1]);
        return c(s);
    }

    /** a sound from the config (sounds.<key>) with a built-in fallback, heard only by this player */
    private void playOr(String key, String defName, float vol, float pitch) {
        String name = pl.getConfig().getString("sounds." + key + ".name", defName);
        if (name == null || name.isBlank()) return;
        p.playSound(p.getLocation(), name, (float) pl.getConfig().getDouble("sounds." + key + ".volume", vol),
                (float) pl.getConfig().getDouble("sounds." + key + ".pitch", pitch));
    }

    /** a firework star item in one color: a round glowing ball, used to build the eye */
    private static ItemStack star(Color c) {
        ItemStack it = new ItemStack(Material.FIREWORK_STAR);
        FireworkEffectMeta m = (FireworkEffectMeta) it.getItemMeta();
        m.setEffect(FireworkEffect.builder().withColor(c).build());
        it.setItemMeta(m);
        return it;
    }

    /** one floating picture that only this player can see and that always turns to face the camera */
    private ItemDisplay spawnStar(Location at, ItemStack it, float scale) {
        ItemDisplay d = at.getWorld().spawn(at, ItemDisplay.class, e -> {
            e.setItemStack(it);
            e.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
            e.setBillboard(Display.Billboard.CENTER);
            e.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(scale, scale, scale), new AxisAngle4f()));
            e.setBrightness(new Display.Brightness(15, 15));
            e.setPersistent(false);
            e.setVisibleByDefault(false);
            e.addScoreboardTag(TAG);
        });
        p.showEntity(pl, d);
        return d;
    }

    private void clearEyes() {
        for (ItemDisplay d : eyeEnts) d.remove();
        eyeEnts.clear();
    }

    /**
     * Sharingan eyes (a red ball, a black rim, a black pupil and three black tomoe) float in front of the player's view and
     * turn. Every eye is 6 small display pictures. No resource pack is needed; only this player sees them.
     */
    private void eyes(int t) {
        if (!pl.getConfig().getBoolean("effects.sharingan", true)) return;
        int n = Math.max(1, Math.min(5, pl.getConfig().getInt("effects.sharingan-count", 3)));
        float sc = (float) pl.getConfig().getDouble("effects.sharingan-scale", 0.9);
        Location e = p.getEyeLocation();
        Vector fwd = e.getDirection().normalize();
        Vector right = fwd.clone().crossProduct(new Vector(0, 1, 0));
        if (right.lengthSquared() < 1e-4) right = new Vector(1, 0, 0);
        right.normalize();
        Vector up = right.clone().crossProduct(fwd).normalize();
        Vector base = e.toVector().add(p.getVelocity());
        if (eyeEnts.isEmpty()) {
            try {
                ItemStack black = star(Color.fromRGB(0x080808)), red = star(Color.fromRGB(0xD40000));
                Location at = e;
                for (int k = 0; k < n; k++) {
                    eyeEnts.add(spawnStar(at, black, sc * 1.12f));      // 0 rim
                    eyeEnts.add(spawnStar(at, red, sc));                // 1 red eye
                    eyeEnts.add(spawnStar(at, black, sc * 0.22f));      // 2 pupil
                    for (int j = 0; j < 3; j++) eyeEnts.add(spawnStar(at, black, sc * 0.26f)); // 3-5 tomoe
                }
            } catch (RuntimeException ex) {
                pl.getLogger().warning("Could not make the Sharingan: " + ex.getMessage());
                clearEyes();
                return;
            }
        }
        for (int k = 0; k < n && k * 6 + 5 < eyeEnts.size(); k++) {
            double ang = t * 0.05 + k * Math.PI * 2 / n;
            Vector center = base.clone().add(fwd.clone().multiply(3.6))
                    .add(right.clone().multiply(Math.cos(ang) * 2.0)).add(up.clone().multiply(Math.sin(ang) * 1.2));
            double spin = t * 0.2 + k * 1.3, rho = sc * 0.3;
            for (int j = 0; j < 6; j++) {
                Vector pos = center.clone().subtract(fwd.clone().multiply(0.03 * j));   // later pictures are a little closer to the camera
                if (j >= 3) {
                    double a = spin + (j - 3) * Math.PI * 2 / 3;
                    pos.add(right.clone().multiply(Math.cos(a) * rho)).add(up.clone().multiply(Math.sin(a) * rho));
                }
                eyeEnts.get(k * 6 + j).teleport(pos.toLocation(e.getWorld()));
            }
        }
                                            }    void start() {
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
        clearEyes();
        if (bar != null) {
            p.hideBossBar(bar);
            bar = null;
        }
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
            playMul("tick", (float) (0.9 + 0.7 * done / Math.max(1, total)));
            addWave(p.getLocation(), 10, 2.4, 0, null);
        }
        aura(ct);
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
        beam(p.getLocation());
        addWave(p.getLocation(), 12, 4.5, 0, null);
        addWave(p.getLocation(), 12, 3.0, 3, null);
        if (fx) p.getWorld().spawnParticle(Particle.FIREWORK, p.getLocation().add(0, 1, 0), 40, 0.3, 0.8, 0.3, 0.25);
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
        if (fx) {
            hi.getWorld().spawnParticle(Particle.END_ROD, hi.clone().add(0, 1, 0), 40, 0.2, 0.2, 0.2, 0.35);
            addWave(hi.clone().add(0, 1, 0), 12, 3.5, 0, null);
        }
        p.showTitle(Title.title(fmt("sky-title"), fmt("sky-sub"),
                Title.Times.times(Duration.ofMillis(100), Duration.ofMillis(1100), Duration.ofMillis(300))));
        pl.setCooldown(p);
        bar = BossBar.bossBar(fmtd("bar-title", "<panda> <c><bold>RTP <dark_gray>· <gray>landing in <white><biome>"), 1f,
                BossBar.Color.GREEN, BossBar.Overlay.PROGRESS);
        p.showBossBar(bar);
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
        if (ht == 1) fallStart = Math.max(5.0, p.getY() - target.getY());
        if (ht == 1) playOr("sharingan", "entity.evoker.prepare_summon", 1.0f, 0.8f);
        if (ht % 2 == 0) marker(fallStart);
        eyes(ht);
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
        if (ft > 15 && p.isSneaking() && pl.getConfig().getBoolean("skip-with-sneak", true)) {   // sneak = skip the fall
            down();
            return;
        }
        double spin = pl.getConfig().getDouble("spin-yaw", 14.0), flip = pl.getConfig().getDouble("flip-speed", 0.35);
        float pitch = flip <= 0 ? -60f : (float) (-90.0 * Math.cos(ft * flip));
        follow((float) (baseYaw + ft * spin), pitch);
        double prog = Math.max(0.0, Math.min(1.0, 1.0 - alt / Math.max(1.0, fallStart)));
        double shake = pl.getConfig().getDouble("effects.shake", 3.0) * prog * prog;
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        p.setRotation((float) (baseYaw + ft * pl.getConfig().getDouble("camera-spin", 4.0) + (rnd.nextDouble() - 0.5) * 2 * shake),
                (float) (55.0 + (rnd.nextDouble() - 0.5) * 2 * shake));
        if (ft % 3 == 0) playMul("fall", (float) (0.8 + 0.9 * prog));
        World w = p.getWorld();
        Location b = p.getLocation();
        w.spawnParticle(Particle.CLOUD, b.clone().add(0, 1, 0), 2, 0.3, 0.4, 0.3, 0.0);
        if (fx) {
            for (int k = 0; k < 4; k++) {                    // a twisting trail above the player
                double a = ft * 0.7 + k * 0.9;
                double r = 0.5 + k * 0.18;
                dust(w, b.getX() + Math.cos(a) * r, b.getY() + 1.2 + k * 0.7, b.getZ() + Math.sin(a) * r, k % 2 == 0 ? col : Color.WHITE, 1.1f);
            }
            if (ft % 2 == 0) w.spawnParticle(Particle.END_ROD, b.getX(), b.getY() + 2.0, b.getZ(), 0, 0, 1, 0, 0.5);
            if (ft % 2 == 0) marker(alt);
        }
        eyes(24 + ft);
        if (ft % 2 == 0) {
            if (bar != null) bar.progress((float) Math.max(0.0, Math.min(1.0, 1.0 - prog)));
            p.sendActionBar(fmtd("fall-bar", "<aqua>▼ <white><bold><m> m <dark_gray>· <gray>Shift to skip", "<m>", String.valueOf((int) alt)));
        }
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
        if (fx) {
            w.spawnParticle(Particle.EXPLOSION, base.clone().add(0, 0.5, 0), 1);
            w.spawnParticle(Particle.SONIC_BOOM, base.clone().add(0, 0.6, 0), 1);
            w.spawnParticle(Particle.FIREWORK, base.clone().add(0, 0.4, 0), 50, 0.5, 0.2, 0.5, 0.3);
            addWave(base, 14, 7.0, 0, bd);
            addWave(base, 14, 5.0, 3, bd);
            addWave(base, 14, 3.5, 6, bd);
        }
        burst(base);
        p.showTitle(Title.title(fmt("land-title"),
                fmt("land-sub", "<x>", String.valueOf(base.getBlockX()), "<z>", String.valueOf(base.getBlockZ()),
                        "<dist>", String.valueOf(start != null && start.getWorld() == base.getWorld()
                                ? Math.round(Math.hypot(base.getX() - start.getX(), base.getZ() - start.getZ())) : 0)),
                Title.Times.times(Duration.ofMillis(100), Duration.ofMillis(2200), Duration.ofMillis(600))));
    }

    private void knee() {
        kt++;
        if (kt <= 7) {                                      // the ground shakes the screen, then it settles
            double sh = pl.getConfig().getDouble("effects.shake", 3.0) * 2.0 * (8 - kt) / 8.0;
            p.setRotation(p.getLocation().getYaw(), (float) (35.0 + (ThreadLocalRandom.current().nextDouble() - 0.5) * 2 * sh));
        } else if (kt == 8) {
            p.setRotation(p.getLocation().getYaw(), 20f);
        }
        if (fx && kt <= 12 && target != null) {             // sparkles shoot up from the landing spot
            World w = target.getWorld();
            ThreadLocalRandom rnd = ThreadLocalRandom.current();
            for (int i = 0; i < 4; i++) {
                double a = rnd.nextDouble() * Math.PI * 2, r = rnd.nextDouble() * 1.4;
                w.spawnParticle(Particle.END_ROD, target.getX() + Math.cos(a) * r, target.getY() + 0.2, target.getZ() + Math.sin(a) * r,
                        0, 0, 1, 0, 0.12 + rnd.nextDouble() * 0.2);
            }
            dust(w, target.getX() + (rnd.nextDouble() - 0.5) * 2, target.getY() + 0.3 + rnd.nextDouble(), target.getZ() + (rnd.nextDouble() - 0.5) * 2, col, 1.4f);
        }
        if (kt >= Math.max(5, pl.getConfig().getInt("knee-ticks", 20))) stop();
    }

    /** stand up again */
    private void release() {
        p.setPose(Pose.STANDING, false);
        p.removePotionEffect(PotionEffectType.SLOWNESS);
        p.removePotionEffect(PotionEffectType.JUMP_BOOST);
    }
                }
