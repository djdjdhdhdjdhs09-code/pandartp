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
        }
