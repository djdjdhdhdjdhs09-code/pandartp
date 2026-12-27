package rw.pandartp;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The "satellite switch" teleport (GTA V style), about 11 seconds.
 * A separate invisible camera entity (a TextDisplay) is shown to the player with a camera packet, so the player stays in
 * survival, sees his own body and the hotbar is hidden. Black bars, the white screen and the clouds are TextDisplays that
 * only this player can see. Every timing, height, color and text is in config.yml (section "cinematic").
 */
final class Cine extends BukkitRunnable {
    private static final String TAG = "pandartp_cine";

    // ───────────── the camera packet (reflection, the Bukkit API only allows it in spectator mode) ─────────────
    private static boolean inited, ready;
    private static String initError = "";
    private static Method getHandlePlayer, getHandleEntity, sendPacket;
    private static Field connection;
    private static Constructor<?> cameraPacket;

    private static synchronized void init() {
        if (inited) return;
        inited = true;
        try {
            Class<?> cp = Class.forName("org.bukkit.craftbukkit.entity.CraftPlayer");
            Class<?> ce = Class.forName("org.bukkit.craftbukkit.entity.CraftEntity");
            Class<?> sp = Class.forName("net.minecraft.server.level.ServerPlayer");
            Class<?> ne = Class.forName("net.minecraft.world.entity.Entity");
            Class<?> pk = Class.forName("net.minecraft.network.protocol.Packet");
            Class<?> sl = Class.forName("net.minecraft.server.network.ServerGamePacketListenerImpl");
            getHandlePlayer = cp.getMethod("getHandle");
            getHandleEntity = ce.getMethod("getHandle");
            connection = sp.getField("connection");
            sendPacket = sl.getMethod("send", pk);
            cameraPacket = Class.forName("net.minecraft.network.protocol.game.ClientboundSetCameraPacket").getConstructor(ne);
            ready = true;
        } catch (Throwable t) {
            ready = false;
            initError = t.toString();
        }
    }

    static boolean supported(PandaRTP pl) {
        init();
        if (!ready) pl.getLogger().warning("Cinematic camera is not available (" + initError + "). The old animation is used.");
        return ready;
    }

    private static void camera(Player p, Entity e) {
        try {
            Object handle = getHandlePlayer.invoke(p);
            Object target = e == null ? handle : getHandleEntity.invoke(e);
            sendPacket.invoke(connection.get(handle), cameraPacket.newInstance(target));
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    /** remove displays that a crash left behind */
    static void cleanup() {
        for (World w : Bukkit.getWorlds()) {
            for (TextDisplay d : w.getEntitiesByClass(TextDisplay.class)) {
                if (d.getScoreboardTags().contains(TAG)) d.remove();
            }
        }
    }

    // ───────────── tracks (heights, distances, pitch over time) ─────────────
    private static double ease(String e, double x) {
        x = Math.max(0, Math.min(1, x));
        return switch (e) {
            case "in" -> x * x * x;
            case "out" -> 1 - Math.pow(1 - x, 4);
            case "in-out" -> x < 0.5 ? 4 * x * x * x : 1 - Math.pow(-2 * x + 2, 3) / 2;
            default -> x;
        };
    }

    private static final class Chan {
        final double init;
        final List<double[]> seg = new ArrayList<>();      // from, to, value
        final List<String> eas = new ArrayList<>();

        Chan(double init) {
            this.init = init;
        }

        double at(double t) {
            double v = init;
            for (int i = 0; i < seg.size(); i++) {
                double[] s = seg.get(i);
                if (t >= s[1]) {
                    v = s[2];
                    continue;
                }
                if (t > s[0]) return v + (s[2] - v) * ease(eas.get(i), (t - s[0]) / (s[1] - s[0]));
                return v;
            }
            return v;
        }
    }

    private static double num(Object o, double def) {
        return o instanceof Number n ? n.doubleValue() : def;
    }

    private Chan chan(String path, String key, double init) {
        Chan c = new Chan(init);
        for (Map<?, ?> m : pl.getConfig().getMapList(path)) {
            if (!m.containsKey(key)) continue;
            double from = num(m.get("from"), 0), to = num(m.get("to"), from + 1);
            if (to <= from) to = from + 1;
            c.seg.add(new double[]{from, to, num(m.get(key), init)});
            Object e = m.get("ease");
            c.eas.add(e == null ? "linear" : String.valueOf(e));
        }
        return c;
    }

    // ───────────── state ─────────────
    private final PandaRTP pl;
    private final Player p;
    private final World world;
    private final ConfigurationSection cfg;
    private final Map<String, Integer> tk = new HashMap<>();
    private final List<Entity> ents = new ArrayList<>();
    private final List<Chunk> tickets = new ArrayList<>();
    private Chan aH, aB, aP, dH, dB, dP;
    private int tl = -1, waited, gap = -1, camSet;
    private volatile Location target;
    private volatile boolean failed, preloaded, arrived, tpFailed;
    private boolean finished, started, prevInv, prevGrav, teleported;
    private String biome = "";
    private String originName = "Overworld";
    private float yaw0, pitch0;
    private Vector eye0, eye1;
    private double feet0, feet1;
    private Location start;
    private TextDisplay cam;
    private List<Panel> hud = new ArrayList<>(), room = new ArrayList<>();
    private final List<TextDisplay> clouds = new ArrayList<>();
    private BossBar bar;
    private String loopSound = "";
    // screen geometry (from config)
    private double fov, aspect, barFrac, boxW, boxH, anchorY, hudD;
    private int smooth;
    private double camBack, camPitch, skyH, aimBelow, aimBlend, landPitch, endBack;

    private final class Panel {
        final TextDisplay e;
        final int kind;           // 0 top bar, 1 bottom bar, 2 white
        final double sy;
        int alpha = -1;

        Panel(TextDisplay e, int kind, double sy) {
            this.e = e;
            this.kind = kind;
            this.sy = sy;
        }
    }

    Cine(PandaRTP pl, Player p, World world, ConfigurationSection cfg) {
        this.pl = pl;
        this.p = p;
        this.world = world;
        this.cfg = cfg;
    }

    private int T(String k, int def) {
        return tk.computeIfAbsent(k, x -> pl.getConfig().getInt("cinematic.ticks." + x, def));
    }

    private double D(String k, double def) {
        return pl.getConfig().getDouble("cinematic." + k, def);
    }

    boolean active() {
        return !finished;
    }

    // ───────────── start / stop ─────────────
    void start() {
        started = true;
        start = p.getLocation().clone();
        yaw0 = start.getYaw();
        pitch0 = start.getPitch();
        fov = D("fov", 70);
        aspect = D("aspect", 2.2222);
        barFrac = D("bar-height", 0.265);
        boxW = D("box-width", 0.15);
        boxH = D("box-height", 0.25);
        anchorY = D("anchor-y", -0.4);
        hudD = D("hud-distance", 0.4);
        smooth = (int) Math.max(0, Math.min(59, D("smooth-ticks", 2)));
        camBack = D("camera.back", 5.5);
        camPitch = D("camera.pitch", 20);
        skyH = D("camera.sky-height", 150);
        aimBelow = D("camera.aim-below", 19);
        aimBlend = Math.max(1, D("camera.aim-blend", 14));
        landPitch = D("camera.land-pitch", 0);
        endBack = D("camera.end-back", 0.45);
        eye0 = start.toVector().add(new Vector(0, p.getEyeHeight(), 0));
        feet0 = start.getY();
        aH = chan("cinematic.ascent", "height", 0);
        aB = chan("cinematic.ascent", "back", 0);
        aP = chan("cinematic.ascent", "pitch", pitch0);
        dH = chan("cinematic.descent", "height", skyH);
        dB = chan("cinematic.descent", "back", camBack);
        dP = chan("cinematic.descent", "pitch", camPitch);
        originName = placeName(start.getWorld());
        prevInv = p.isInvulnerable();
        prevGrav = p.hasGravity();
        p.setInvulnerable(true);
        p.setGravity(false);
        p.setVelocity(new Vector(0, 0, 0));
        pl.finder().find(world, cfg.getInt("min", 500), cfg.getInt("max", 5000), cfg.getInt("center-x", 0), cfg.getInt("center-z", 0))
                .thenAccept(loc -> {
                    if (finished) return;
                    if (loc == null) {
                        failed = true;
                        return;
                    }
                    biome = nice(loc.getBlock().getBiome().getKey().getKey().replace('_', ' '));
                    target = loc;
                    preload(loc);
                });
        runTaskTimer(pl, 0L, 1L);
    }    private String placeName(World w) {
        String n = pl.getConfig().getString("cinematic.names." + w.getName(), null);
        if (n != null) return n;
        return pl.getConfig().getString("cinematic.names." + w.getEnvironment().name(), nice(w.getName().replace('_', ' ')));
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

    /** load the chunks around the destination and keep them loaded until the animation is over */
    private void preload(Location loc) {
        int r = (int) Math.max(1, Math.min(6, D("preload-radius", 3)));
        int cx = loc.getBlockX() >> 4, cz = loc.getBlockZ() >> 4;
        List<CompletableFuture<Chunk>> fs = new ArrayList<>();
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) fs.add(loc.getWorld().getChunkAtAsync(cx + dx, cz + dz, true));
        }
        CompletableFuture.allOf(fs.toArray(new CompletableFuture[0])).whenComplete((v, err) -> Bukkit.getScheduler().runTask(pl, () -> {
            for (CompletableFuture<Chunk> f : fs) {
                Chunk c = f.getNow(null);
                if (c == null) continue;
                if (finished) continue;
                c.addPluginChunkTicket(pl);
                tickets.add(c);
            }
            if (err != null) failed = true;
            preloaded = !finished;
        }));
    }

    /** safe to call any number of times; resetCamera = give the normal view back */
    void stop(boolean resetCamera) {
        if (finished) return;
        finished = true;
        if (started) {
            try {
                cancel();
            } catch (IllegalStateException ignored) {
            }
        }
        if (resetCamera && p.isOnline()) {
            try {
                camera(p, null);
            } catch (RuntimeException ignored) {
            }
        }
        for (Entity e : ents) e.remove();
        ents.clear();
        clouds.clear();
        hud.clear();
        room.clear();
        if (bar != null) {
            p.hideBossBar(bar);
            bar = null;
        }
        if (p.isOnline()) {
            if (!loopSound.isEmpty()) p.stopSound(loopSound);
            p.setInvulnerable(prevInv);
            p.setGravity(prevGrav);
        }
        for (Chunk c : tickets) c.removePluginChunkTicket(pl);
        tickets.clear();
        pl.cines.remove(p.getUniqueId());
    }

    /** sneak: before the clouds = cancel; during the descent = skip to the destination */
    void onSneak() {
        if (finished) return;
        if (tl < T("clouds-from", 88)) {
            stop(true);
            p.clearTitle();
            p.sendActionBar(Component.empty());
            pl.say(p, "cine-cancelled");
        } else if (teleported && tl >= T("sky-start", 173)) {
            finish();
        }
    }

    void abort(String key) {
        if (finished) return;
        stop(true);
        p.clearTitle();
        p.sendActionBar(Component.empty());
        pl.say(p, key);
    }

    // ───────────── text helpers ─────────────
    private String fill(String s) {
        String dist = start != null && target != null && start.getWorld() == target.getWorld()
                ? String.valueOf(Math.round(Math.hypot(target.getX() - start.getX(), target.getZ() - start.getZ()))) : "0";
        s = s.replace("<icon>", pl.getConfig().getString("cinematic.icon", "<sprite:items:item/oak_sapling>"))
                .replace("<biome>", biome).replace("<BIOME>", biome.toUpperCase())
                .replace("<origin>", originName).replace("<world>", target != null ? placeName(target.getWorld()) : "")
                .replace("<dist>", dist);
        if (target != null) {
            s = s.replace("<x>", String.valueOf(target.getBlockX())).replace("<y>", String.valueOf(target.getBlockY()))
                    .replace("<z>", String.valueOf(target.getBlockZ()));
        }
        return s;
    }

    private Component text(String key, String def, String... kv) {
        String s = fill(pl.getConfig().getString("cinematic.text." + key, def));
        for (int i = 0; i + 1 < kv.length; i += 2) s = s.replace(kv[i], kv[i + 1]);
        return PandaRTP.MM.deserialize(s);
    }

    private static Title.Times times(int in, int stay, int out) {
        return Title.Times.times(Duration.ofMillis(in * 50L), Duration.ofMillis(stay * 50L), Duration.ofMillis(out * 50L));
    }

    // ───────────── geometry ─────────────
    private static Vector fwd(double yaw) {
        double a = Math.toRadians(yaw);
        return new Vector(-Math.sin(a), 0, Math.cos(a));
    }

    private static Vector view(double yaw, double pitch) {
        double a = Math.toRadians(yaw), b = Math.toRadians(pitch);
        return new Vector(-Math.sin(a) * Math.cos(b), -Math.sin(b), Math.cos(a) * Math.cos(b));
    }

    private static Vector upv(double yaw, double pitch) {
        double a = Math.toRadians(yaw), b = Math.toRadians(pitch);
        return new Vector(-Math.sin(a) * Math.sin(b), Math.cos(b), Math.cos(a) * Math.sin(b));
    }

    private record Pose(Vector pos, float yaw, float pitch) {
    }

    private Pose poseAscent() {
        return poseAscentAt(tl);
    }

    private Pose poseAscentAt(int t) {
        Vector pos = eye0.clone().subtract(fwd(yaw0).multiply(aB.at(t))).add(new Vector(0, aH.at(t), 0));
        return new Pose(pos, yaw0, (float) aP.at(t));
    }

    private Pose poseDescent() {
        double h = dH.at(tl), b = dB.at(tl), pt = dP.at(tl);
        Vector pos = eye1.clone().subtract(fwd(yaw0).multiply(b)).add(new Vector(0, h, 0));
        int gf = T("glide-from", 215), gt = T("glide-to", 222);
        double g = ease("in-out", (tl - gf) / (double) Math.max(1, gt - gf));
        double aimW = Math.max(0, Math.min(1, (aimBelow + aimBlend - h) / aimBlend)) * (1 - g);
        double aim = Math.toDegrees(Math.atan2(pos.getY() - eye1.getY(), Math.hypot(pos.getX() - eye1.getX(), pos.getZ() - eye1.getZ())));
        double base = pt + (landPitch - pt) * g;
        return new Pose(pos, yaw0, (float) (base + (aim - base) * aimW));
    }

    private Pose pose() {
        return teleported ? poseDescent() : poseAscent();
    }

    private double heightNow(Pose ps) {
        return ps.pos().getY() - (teleported ? feet1 : feet0);
    }

    // ───────────── entities ─────────────
    private TextDisplay disp(World w, Vector at, float yaw, float pitch, Color bg, double sx, double sy, boolean center) {
        TextDisplay d = w.spawn(new Location(w, at.getX(), at.getY(), at.getZ(), yaw, pitch), TextDisplay.class, e -> {
            e.text(Component.text(" "));
            e.setDefaultBackground(false);
            e.setBackgroundColor(bg);
            e.setShadowed(false);
            e.setBillboard(center ? Display.Billboard.CENTER : Display.Billboard.FIXED);
            e.setBrightness(new Display.Brightness(15, 15));
            e.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f((float) sx, (float) sy, 1f), new AxisAngle4f()));
            e.setTeleportDuration(smooth);
            e.setViewRange(4f);
            e.setPersistent(false);
            e.setVisibleByDefault(false);
            e.addScoreboardTag(TAG);
        });
        p.showEntity(pl, d);
        ents.add(d);
        return d;
    }

    private double screenH() {
        return 2 * hudD * Math.tan(Math.toRadians(fov / 2));
    }

    /** white screen + two black bars, locked in front of a camera pose */
    private List<Panel> makePanels(World w, Pose ps, int whiteAlpha) {
        List<Panel> l = new ArrayList<>();
        double H = screenH(), W = H * aspect * 1.25, barH = H * barFrac;
        double sx = W / boxW;
        double syWhite = H * 1.25 / boxH, syBar = barH * 1.04 / boxH;
        l.add(new Panel(disp(w, ps.pos(), ps.yaw() + 180, -ps.pitch(), Color.fromARGB(whiteAlpha, 255, 255, 255), sx, syWhite, false), 2, syWhite));
        l.add(new Panel(disp(w, ps.pos(), ps.yaw() + 180, -ps.pitch(), Color.fromARGB(255, 0, 0, 0), sx, syBar, false), 0, syBar));
        l.add(new Panel(disp(w, ps.pos(), ps.yaw() + 180, -ps.pitch(), Color.fromARGB(255, 0, 0, 0), sx, syBar, false), 1, syBar));
        for (Panel pn : l) pn.alpha = pn.kind == 2 ? whiteAlpha : 255;
        placePanels(l, ps, barVis(), whiteAlpha);
        return l;
    }

    private void placePanels(List<Panel> l, Pose ps, double vis, int whiteAlpha) {
        Vector v = view(ps.yaw(), ps.pitch()), u = upv(ps.yaw(), ps.pitch());
        double H = screenH(), barH = H * barFrac;
        for (Panel pn : l) {
            double off = switch (pn.kind) {
                case 0 -> H / 2 - barH / 2 + (1 - vis) * barH * 1.08;
                case 1 -> -(H / 2 - barH / 2) - (1 - vis) * barH * 1.08;
                default -> 0;
            };
            double d = pn.kind == 2 ? hudD + 0.03 : hudD;
            Vector c = ps.pos().clone().add(v.clone().multiply(d)).add(u.clone().multiply(off));
            c.subtract(u.clone().multiply(anchorY * boxH * pn.sy));
            pn.e.teleport(new Location(pn.e.getWorld(), c.getX(), c.getY(), c.getZ(), ps.yaw() + 180, -ps.pitch()));
            if (pn.kind == 2 && pn.alpha != whiteAlpha) {
                pn.alpha = whiteAlpha;
                pn.e.setBackgroundColor(Color.fromARGB(Math.max(0, Math.min(255, whiteAlpha)), 255, 255, 255));
            }
        }
    }

    private void remove(List<Panel> l) {
        for (Panel pn : l) {
            pn.e.remove();
            ents.remove(pn.e);
        }
        l.clear();
    }

    private double barVis() {
        int i0 = T("bars-in-from", 13), i1 = T("bars-in-to", 17), o0 = T("bars-out-from", 203), o1 = T("bars-out-to", 207);
        if (tl < i0) return 0;
        if (tl < i1) return ease("out", (tl - i0) / (double) (i1 - i0));
        if (tl < o0) return 1;
        if (tl < o1) return 1 - ease("in", (tl - o0) / (double) (o1 - o0));
        return 0;
    }

    private int whiteAlpha() {
        int wf = T("white-from", 100), wt = T("white-to", 104), pf = T("parts-from", 180), pt = T("parts-to", 186);
        int vf = T("veil-from", 204), vt = T("veil-to", 215), veil = (int) D("veil-alpha", 70);
        if (tl < wf) return 0;
        if (tl < wt) return (int) (255 * (tl - wf + 1.0) / (wt - wf + 1.0));
        if (tl < pf) return 255;
        if (tl < pt) return (int) (255 * (1 - (tl - pf) / (double) (pt - pf)));
        if (tl < vf) return 0;
        if (tl < vt) return (int) (veil * (1 - (tl - vf) / (double) (vt - vf)));
        return 0;
    }    private static final String[] CLOUD = {"#FFFFFF", "#F0F3F5", "#E6EBEF"};

    private static Color hex(String h) {
        return Color.fromRGB(Integer.parseInt(h.replace("#", ""), 16));
    }

    /**
     * a cluster of flat white squares in front of a pose. fly = they travel to endPos (the camera) over `dur` ticks;
     * otherwise they stay and are returned for a later "part" movement.
     */
    private void cloudsAhead(World w, Pose ps, int count, double dMin, double dMax, double cover, double sMin, double sMax) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        Vector v = view(ps.yaw(), ps.pitch()), u = upv(ps.yaw(), ps.pitch()), r = v.clone().crossProduct(u);
        for (int i = 0; i < count; i++) {
            double d = dMin + rnd.nextDouble() * (dMax - dMin);
            double H = 2 * d * Math.tan(Math.toRadians(fov / 2)), W = H * aspect;
            double x = (rnd.nextDouble() * 2 - 1) * W * 0.5 * cover, y = (rnd.nextDouble() * 2 - 1) * H * 0.5 * cover;
            double s = sMin + rnd.nextDouble() * (sMax - sMin), asp = 0.7 + rnd.nextDouble() * 0.6;
            Vector at = ps.pos().clone().add(v.clone().multiply(d)).add(r.clone().multiply(x)).add(u.clone().multiply(y));
            TextDisplay c = disp(w, at, 0, 0, hex(CLOUD[rnd.nextInt(3)]).setAlpha(255), s * asp / boxW, s / boxH, true);
            c.setTeleportDuration(0);
            clouds.add(c);
        }
    }

    /** move every cloud (local camera frame: x right, y up, z toward the camera) over dur ticks */
    private void moveClouds(Pose ps, Vector endPos, boolean toCamera, int dur) {
        Vector v = view(ps.yaw(), ps.pitch()), u = upv(ps.yaw(), ps.pitch()), r = v.clone().crossProduct(u);
        double H = 2 * 6 * Math.tan(Math.toRadians(fov / 2)), spread = H * aspect * 0.9;
        for (TextDisplay c : clouds) {
            Vector from = c.getLocation().toVector();
            Vector dl = toCamera ? endPos.clone().subtract(from) : from.clone().subtract(ps.pos());
            double tx, ty, tz;
            if (toCamera) {
                tx = dl.dot(r);
                ty = dl.dot(u);
                tz = -dl.dot(v) + 0.2;
            } else {
                double ox = dl.dot(r), oy = dl.dot(u), n = Math.max(0.001, Math.hypot(ox, oy));
                tx = ox / n * spread;
                ty = oy / n * spread;
                tz = 0;
            }
            Transformation old = c.getTransformation();
            c.setInterpolationDelay(0);
            c.setInterpolationDuration(dur);
            c.setTransformation(new Transformation(new Vector3f((float) tx, (float) ty, (float) tz), old.getLeftRotation(), old.getScale(), old.getRightRotation()));
        }
    }

    private void clearClouds() {
        for (TextDisplay c : clouds) {
            c.remove();
            ents.remove(c);
        }
        clouds.clear();
    }

    // ───────────── sounds ─────────────
    private void sound(String name, double vol, double pitch) {
        if (name == null || name.isBlank()) return;
        p.playSound(p.getLocation(), name, (float) vol, (float) pitch);
    }

    private void sounds() {
        for (Map<?, ?> m : pl.getConfig().getMapList("cinematic.sounds")) {
            if ((int) num(m.get("tick"), -1) == tl) sound(String.valueOf(m.get("sound")), num(m.get("volume"), 1), num(m.get("pitch"), 1));
        }
        int lf = T("loop-from", 11), lt = T("loop-to", 218), iv = Math.max(1, T("loop-interval", 25));
        String name = pl.getConfig().getString("cinematic.loop.sound", "item.elytra.flying");
        if (tl >= lf && tl < lt && (tl - lf) % iv == 0) {
            loopSound = name;
            sound(name, D("loop.volume", 0.8), D("loop.pitch", 1.0));
        }
        if (tl == lt && !loopSound.isEmpty()) p.stopSound(loopSound);
    }

    // ───────────── the timeline ─────────────
    @Override
    public void run() {
        if (finished) return;
        if (!p.isOnline() || p.isDead()) {
            stop(false);
            return;
        }
        p.setVelocity(new Vector(0, 0, 0));
        int tpTick = T("teleport", 106);
        if (!teleported && tl >= tpTick - 1) {                       // wait in white until the place is found and loaded
            if (failed) {
                abort("no-spot");
                return;
            }
            if (target == null || !preloaded) {
                if (++waited > D("max-wait-ticks", 400)) {
                    abort("no-spot");
                    return;
                }
                hold();
                return;
            }
        }
        tl++;
        step(tpTick);
    }

    /** nothing new happens: keep the pose and the white screen */
    private void hold() {
        if (cam != null && !hud.isEmpty()) {
            Pose ps = poseAscent();
            cam.teleport(new Location(cam.getWorld(), ps.pos().getX(), ps.pos().getY(), ps.pos().getZ(), ps.yaw(), ps.pitch()));
            placePanels(hud, ps, 1, 255);
        }
    }

    private void step(int tpTick) {
        sounds();
        int takeoff = T("takeoff", 2);
        if (tl == 0) {
            cam = disp(start.getWorld(), eye0, yaw0, pitch0, Color.fromARGB(0, 0, 0, 0), 1, 1, false);
        }
        if (tl == takeoff) {
            try {
                camera(p, cam);
            } catch (RuntimeException ex) {
                pl.getLogger().warning("Camera packet failed: " + ex.getMessage());
                abort("cine-failed");
                return;
            }
            p.showTitle(Title.title(text("takeoff-title", "<bold><gradient:#9DD2FB:#4C83D5>TAKING OFF</gradient></bold>"),
                    text("takeoff-sub", "<#AAAAAA>Sneak to stay here"), times(4, 32, 8)));
            bar = BossBar.bossBar(text("bar-1", "<#9FD2FA><bold>RTP</bold> <dark_gray>· <gray>taking off from the <white><origin>"), 0f, BossBar.Color.BLUE, BossBar.Overlay.PROGRESS);
            p.showBossBar(bar);
        }
        if (tl == takeoff + 1) hud = makePanels(start.getWorld(), poseAscent(), 0);
        // ----- camera and bars follow the track -----
        if (!teleported && tl >= takeoff) {
            Pose ps = poseAscent();
            cam.teleport(new Location(cam.getWorld(), ps.pos().getX(), ps.pos().getY(), ps.pos().getZ(), ps.yaw(), ps.pitch()));
            if (!hud.isEmpty()) placePanels(hud, ps, barVis(), whiteAlpha());
            actionBar(ps);
        }
        // ----- bossbar -----
        if (bar != null && tl >= takeoff) {
            int bf = T("bar-full", 178);
            bar.progress((float) Math.max(0, Math.min(1, (tl - takeoff) / (double) (bf - takeoff))));
        }
        // ----- clouds flying into the camera -----
        int cs = T("clouds-from", 88), ce = T("clouds-to", 104);
        if (tl == cs - 1 && !teleported) {
            Pose ps = poseAscent();
            cloudsAhead(start.getWorld(), ps, (int) D("cloud-count", 36), 16, 40, 0.55, 3, 12);
        }
        if (tl == cs && !teleported && !clouds.isEmpty()) {
            moveClouds(poseAscent(), poseAscentAt(ce).pos(), true, ce - cs);
        }
        if (tl == ce + 2) clearClouds();
        // ----- teleport -----
        if (tl == tpTick && !teleported) teleportNow();
        if (teleported) afterTeleport();
        if (tl >= T("end", 222)) finish();
    }

    private void actionBar(Pose ps) {
        int h = (int) Math.max(0, Math.round(heightNow(ps)));
        if (!teleported) {
            if (tl >= T("up-from", 15) && tl <= T("up-to", 74) && tl % 2 == 0)
                p.sendActionBar(text("actionbar-up", "<#7FD0FF>▲ <white><m> <gray>m · Shift to stay here", "<m>", String.valueOf(h)));
            else if (tl >= T("over-from", 75) && tl <= T("over-to", 90) && tl % 10 == 5)
                p.sendActionBar(text("actionbar-over", "<#7FD0FF>● <gray>over the clouds · Shift to stay here"));
            else if (tl == T("through", 91))
                p.sendActionBar(text("actionbar-through", "<#7FD0FF>● <gray>through the clouds..."));
        }
    }

    private void teleportNow() {
        Location dest = target.clone();
        dest.setYaw(yaw0);
        dest.setPitch((float) camPitch);
        eye1 = dest.toVector().add(new Vector(0, p.getEyeHeight(), 0));
        feet1 = dest.getY();
        teleported = true;
        pl.setCooldown(p);
        // the white room with the bars is built at the destination first, so nothing flickers while the view changes
        Pose roomPose = new Pose(eye1, yaw0, (float) camPitch);
        room = makePanels(dest.getWorld(), roomPose, 255);
        remove(hud);
        if (cam != null) {
            cam.remove();
            ents.remove(cam);
            cam = null;
        }
        clearClouds();
        p.teleportAsync(dest).thenAccept(ok -> Bukkit.getScheduler().runTask(pl, () -> {
            if (ok) arrived = true;
            else tpFailed = true;
        }));
    }

    private void afterTeleport() {
        if (tpFailed) {
            abort("no-spot");
            return;
        }
        int sky = T("sky-start", 173);
        // ----- the new camera above the destination -----
        if (arrived) {
            gap++;
            if (gap == 3) {
                Pose ps = poseDescent();
                cam = disp(target.getWorld(), ps.pos(), ps.yaw(), ps.pitch(), Color.fromARGB(0, 0, 0, 0), 1, 1, false);
                hud = makePanels(target.getWorld(), ps, 255);
            }
            if (gap == 5 && cam != null) {
                try {
                    camera(p, cam);
                    camSet = 1;
                } catch (RuntimeException ex) {
                    abort("cine-failed");
                    return;
                }
            }
            if (gap == 6) remove(room);
        }
        // ----- titles, bossbar text -----
        if (tl == T("biome", 112)) {
            p.showTitle(Title.title(text("biome-title", "<icon> <bold><gradient:#FFCCE7:#A0D4FF><BIOME></gradient></bold>"),
                    text("biome-sub", "<white><dist>m away · X <x> Z <z>"), times(4, 70, 12)));
            if (bar != null) bar.name(text("bar-2", "<icon> <#9FD2FA><bold>RTP</bold> <dark_gray>· <gray>landing in <white><biome>"));
        }
        if (cam != null && camSet == 1) {
            Pose ps = poseDescent();
            cam.teleport(new Location(cam.getWorld(), ps.pos().getX(), ps.pos().getY(), ps.pos().getZ(), ps.yaw(), ps.pitch()));
            if (!hud.isEmpty()) placePanels(hud, ps, barVis(), whiteAlpha());
            if (tl >= sky && tl % 2 == 0 && tl < T("end", 222))
                p.sendActionBar(text("actionbar-down", "<#7FD0FF>▼ <white><m> <gray>m · Shift to skip", "<m>", String.valueOf((int) Math.max(0, Math.round(heightNow(ps))))));
            // clouds part
            int pf = T("parts-from", 180), pt = T("parts-to", 186);
            if (tl == pf - 3) cloudsAhead(target.getWorld(), ps, (int) D("cloud-count", 36), 3, 9, 1.1, 4, 11);
            if (tl == pf && !clouds.isEmpty()) moveClouds(ps, ps.pos(), false, pt - pf);
            if (tl == pt + 3) clearClouds();
        }
    }

    /** the end: the camera glided into the eyes, give the normal view back */
    private void finish() {
        if (finished) return;
        if (teleported && p.isOnline()) {
            p.setRotation(yaw0, (float) landPitch);
        }
        stop(true);
        p.clearTitle();
        if (teleported) {
            pl.protect(p, pl.getConfig().getInt("protect-seconds", 5));
            sound(pl.getConfig().getString("cinematic.land-sound", ""), 1, 1);
            for (String line : pl.getConfig().getStringList("cinematic.chat")) {
                String s = fill(line);
                p.sendMessage(PandaRTP.MM.deserialize(s));
            }
        }
    }
}
