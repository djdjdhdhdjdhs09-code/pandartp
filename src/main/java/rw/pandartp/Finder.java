package rw.pandartp;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

/** Finds a safe random spot. Chunks are loaded asynchronously, so the server does not freeze. */
final class Finder {
    private final PandaRTP pl;

    Finder(PandaRTP pl) {
        this.pl = pl;
    }

    /** completes with a safe location, or null when none was found (always completes on the main thread) */
    CompletableFuture<Location> find(World w, int min, int max, int cx, int cz) {
        CompletableFuture<Location> out = new CompletableFuture<>();
        attempt(w, Math.max(0, min), Math.max(min + 1, max), cx, cz, Math.max(1, pl.getConfig().getInt("max-tries", 30)), out);
        return out;
    }

    private void attempt(World w, int min, int max, int cx, int cz, int left, CompletableFuture<Location> out) {
        if (left <= 0) {
            out.complete(null);
            return;
        }
        ThreadLocalRandom r = ThreadLocalRandom.current();
        double ang = r.nextDouble() * Math.PI * 2, dist = min + r.nextDouble() * (max - min);
        int x = (int) Math.round(cx + Math.cos(ang) * dist), z = (int) Math.round(cz + Math.sin(ang) * dist);
        if (!w.getWorldBorder().isInside(new Location(w, x, 64, z))) {
            attempt(w, min, max, cx, cz, left - 1, out);
            return;
        }
        w.getChunkAtAsync(x >> 4, z >> 4, true).whenComplete((chunk, err) -> Bukkit.getScheduler().runTask(pl, () -> {
            Location loc = null;
            if (err == null) {
                try {
                    loc = safe(w, x, z);
                } catch (RuntimeException ignored) {
                }
            }
            if (loc != null) out.complete(loc);
            else attempt(w, min, max, cx, cz, left - 1, out);
        }));
    }

    private static boolean bad(Block g) {
        Material t = g.getType();
        return t == Material.MAGMA_BLOCK || t == Material.CACTUS || t == Material.FIRE || t == Material.SOUL_FIRE
                || t == Material.CAMPFIRE || t == Material.SOUL_CAMPFIRE || t == Material.POWDER_SNOW
                || t == Material.SWEET_BERRY_BUSH || t == Material.WITHER_ROSE || t == Material.BEDROCK
                || Tag.LEAVES.isTagged(t);
    }

    private static boolean room(World w, int x, int y, int z) {
        Block a = w.getBlockAt(x, y + 1, z), b = w.getBlockAt(x, y + 2, z);
        return a.isPassable() && b.isPassable() && !a.isLiquid() && !b.isLiquid();
    }

    private static Location safe(World w, int x, int z) {
        if (w.getEnvironment() == World.Environment.NETHER) {
            for (int y = Math.min(120, w.getMaxHeight() - 3); y >= 32; y--) {
                Block g = w.getBlockAt(x, y, z);
                if (!g.getType().isSolid() || bad(g) || !room(w, x, y, z)) continue;
                return new Location(w, x + 0.5, y + 1, z + 0.5);
            }
            return null;
        }
        int y = w.getHighestBlockYAt(x, z);
        if (y < w.getMinHeight() + 5) return null;
        Block g = w.getBlockAt(x, y, z);
        if (!g.getType().isSolid() || bad(g) || !room(w, x, y, z)) return null;
        return new Location(w, x + 0.5, y + 1, z + 0.5);
    }
  }
