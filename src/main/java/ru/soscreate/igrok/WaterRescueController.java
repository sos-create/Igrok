package ru.soscreate.igrok;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

/**
 * Emergency swimming controller. It temporarily overrides ordinary ground
 * navigation while the bot is in water, keeps its head above the surface and
 * steers toward the nearest safe, already-loaded shoreline.
 */
final class WaterRescueController {
    private final Player bot;
    private Location lastShore;
    private int tickCounter;
    private int nextShoreSearchTick;

    WaterRescueController(Player bot) {
        this.bot = bot;
    }

    boolean tick() {
        if (bot == null || !bot.isValid() || bot.isDead()) return false;
        tickCounter++;
        Location current = bot.getLocation();
        Block feet = current.getBlock();
        Block eyes = bot.getEyeLocation().getBlock();
        boolean wet = bot.isInWater() || feet.isLiquid() || eyes.isLiquid();
        if (!wet) {
            if (bot.isSwimming()) bot.setSwimming(false);
            lastShore = null;
            nextShoreSearchTick = tickCounter;
            return false;
        }

        bot.setSprinting(false);
        bot.setSwimming(true);
        boolean shoreInvalid = lastShore != null && (lastShore.getWorld() != bot.getWorld()
                || current.distanceSquared(lastShore) < 2.25 || !isSafeShore(lastShore));
        if ((lastShore == null || shoreInvalid) && tickCounter >= nextShoreSearchTick) {
            lastShore = findNearestShore(current, 12);
            nextShoreSearchTick = tickCounter + 20;
        }

        Vector direction;
        if (lastShore != null) {
            direction = lastShore.toVector().subtract(current.toVector());
            direction.setY(0.0);
        } else {
            // No shoreline in loaded terrain: stay afloat in place rather than
            // blindly swimming in the current facing direction.
            direction = new Vector(0, 0, 0);
            if (bot instanceof org.bukkit.craftbukkit.entity.CraftPlayer craft
                    && craft.getHandle() instanceof IgrokServerPlayer fake) {
                fake.clearMovementIntent();
            } else {
                Vector drift = bot.getVelocity();
                bot.setVelocity(new Vector(drift.getX() * 0.55, drift.getY(), drift.getZ() * 0.55));
            }
        }
        if (direction.lengthSquared() > 0.001) {
            direction.normalize();
            float yaw = (float) Math.toDegrees(Math.atan2(-direction.getX(), direction.getZ()));
            bot.setRotation(yaw, Math.min(25.0F, Math.max(-25.0F, bot.getLocation().getPitch())));
            if (bot instanceof org.bukkit.craftbukkit.entity.CraftPlayer craft
                    && craft.getHandle() instanceof IgrokServerPlayer fake) {
                fake.setMovementIntent(direction.getX(), direction.getZ(), 0.19);
            } else {
                Vector velocity = bot.getVelocity();
                bot.setVelocity(new Vector(direction.getX() * 0.19, velocity.getY(), direction.getZ() * 0.19));
            }
        }

        Vector velocity = bot.getVelocity();
        // A small positive impulse counters gravity while submerged. At the
        // surface it is reduced to avoid repeatedly launching out of the water.
        double lift = eyes.isLiquid() ? 0.14 : 0.02;
        double vertical = Math.max(velocity.getY(), lift);
        bot.setVelocity(new Vector(velocity.getX(), vertical, velocity.getZ()));
        bot.setRemainingAir(bot.getMaximumAir());
        return true;
    }

    private Location findNearestShore(Location origin, int radius) {
        World world = origin.getWorld();
        if (world == null) return null;
        int ox = origin.getBlockX();
        int oy = origin.getBlockY();
        int oz = origin.getBlockZ();
        Location best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int x = ox + dx;
                int z = oz + dz;
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = Math.max(world.getMinHeight() + 1, oy - 8);
                     y <= Math.min(world.getMaxHeight() - 2, oy + 5); y++) {
                    Location candidate = new Location(world, x + 0.5, y, z + 0.5);
                    if (!isSafeShore(candidate)) continue;
                    double horizontal = dx * dx + dz * dz;
                    double vertical = Math.abs(y - oy);
                    double score = horizontal + vertical * vertical * 2.5;
                    if (score < bestScore) {
                        bestScore = score;
                        best = candidate;
                    }
                }
            }
        }
        return best;
    }

    private boolean isSafeShore(Location location) {
        if (location == null || location.getWorld() != bot.getWorld()) return false;
        World world = location.getWorld();
        int x = location.getBlockX(), y = location.getBlockY(), z = location.getBlockZ();
        if (y <= world.getMinHeight() || y + 1 >= world.getMaxHeight()
                || !world.isChunkLoaded(x >> 4, z >> 4)
                || !world.getWorldBorder().isInside(location)) return false;
        Block feet = world.getBlockAt(x, y, z);
        Block head = world.getBlockAt(x, y + 1, z);
        Block floor = world.getBlockAt(x, y - 1, z);
        return feet.isPassable() && head.isPassable()
                && !feet.isLiquid() && !head.isLiquid()
                && floor.getType().isSolid() && !floor.isLiquid()
                && !hazard(feet.getType()) && !hazard(head.getType()) && !hazard(floor.getType());
    }

    private boolean hazard(Material material) {
        return switch (material) {
            case LAVA, FIRE, SOUL_FIRE, MAGMA_BLOCK, CAMPFIRE, SOUL_CAMPFIRE,
                    CACTUS, SWEET_BERRY_BUSH, WITHER_ROSE, POWDER_SNOW,
                    POINTED_DRIPSTONE -> true;
            default -> false;
        };
    }
}
