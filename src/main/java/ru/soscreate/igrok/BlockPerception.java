package ru.soscreate.igrok;

import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;

/**
 * Server-side block perception: material identity, distance and actual ray visibility.
 * This is not a screenshot/texture renderer. It reads the same block types and
 * collision geometry that the server uses, and it never identifies opaque blocks
 * through walls. Ordinary glass and wooden fences are transparent sight exceptions.
 */
final class BlockPerception {
    record Observation(Material material, Location location, double distance) { }

    private BlockPerception() { }

    static boolean canSee(Location eye, Block target, double maxDistance) {
        return canSee(eye, target, maxDistance, false);
    }

    static boolean canSee(Location eye, Block target, double maxDistance, boolean leavesTransparent) {
        if (eye == null || eye.getWorld() == null || target == null
                || target.getWorld() != eye.getWorld() || maxDistance <= 0.0) return false;
        World world = eye.getWorld();
        if (!world.isChunkLoaded(target.getX() >> 4, target.getZ() >> 4)) return false;

        // A player can see a block's exposed side even when its centre is hidden
        // by the block directly above it. Test the centre first, then six points
        // just inside its faces. Every accepted point still needs a real ray hit
        // on this exact block; solid walls and terrain are never looked through.
        double x = target.getX();
        double y = target.getY();
        double z = target.getZ();
        double[][] samples = {
                {0.50, 0.50, 0.50},
                {0.50, 0.06, 0.50}, {0.50, 0.94, 0.50},
                {0.06, 0.50, 0.50}, {0.94, 0.50, 0.50},
                {0.50, 0.50, 0.06}, {0.50, 0.50, 0.94}
        };
        for (double[] sample : samples) {
            Location point = new Location(world, x + sample[0], y + sample[1], z + sample[2]);
            if (canSeePoint(eye, target, point, maxDistance, leavesTransparent)) return true;
        }
        return false;
    }

    private static boolean canSeePoint(Location eye, Block target, Location point,
                                       double maxDistance, boolean leavesTransparent) {
        Vector direction = point.toVector().subtract(eye.toVector());
        double distance = direction.length();
        if (distance < 0.01) return true;
        if (distance > maxDistance) return false;
        direction.normalize();

        World world = eye.getWorld();
        Location rayStart = eye.clone();
        double travelled = 0.0;
        for (int pass = 0; pass < 8 && travelled < distance; pass++) {
            double remaining = distance - travelled;
            RayTraceResult hit = world.rayTraceBlocks(
                    rayStart, direction, remaining, FluidCollisionMode.NEVER, true);
            if (hit == null || hit.getHitBlock() == null) return true;

            Block hitBlock = hit.getHitBlock();
            if (sameBlock(hitBlock, target)) return true;
            String hitName = hitBlock.getType().name();
            boolean leafScreen = leavesTransparent && hitName.endsWith("_LEAVES");
            if (!isTransparentForVision(hitBlock.getType()) && !leafScreen) return false;

            double advance = rayStart.toVector().distance(hit.getHitPosition()) + 0.06;
            if (!Double.isFinite(advance) || advance < 0.02) advance = 0.06;
            travelled += advance;
            rayStart = eye.clone().add(direction.clone().multiply(travelled));
        }
        return travelled >= distance - 0.05;
    }

    /**
     * Checks whether a player can place a block at an empty target by looking at
     * the target itself or at a real solid support face (below or beside it).
     * This mirrors normal Minecraft placement: players aim at the support block,
     * not at the air cell that will receive the new block.
     */
    static boolean canPlaceAt(Location eye, Block target, double maxDistance) {
        if (eye == null || eye.getWorld() == null || target == null
                || target.getWorld() != eye.getWorld()) return false;
        if (canSee(eye, target, maxDistance)) return true;

        BlockFace[] supportFaces = {
                BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH,
                BlockFace.EAST, BlockFace.WEST, BlockFace.UP
        };
        World world = target.getWorld();
        for (BlockFace face : supportFaces) {
            int x = target.getX() + face.getModX();
            int y = target.getY() + face.getModY();
            int z = target.getZ() + face.getModZ();
            if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
            Block support = world.getBlockAt(x, y, z);
            if (!support.getType().isSolid() || support.isLiquid()) continue;
            if (canSee(eye, support, maxDistance)) return true;
        }
        return false;
    }

    /**
     * Nearby solid surfaces visible from the bot's eye position. Unlike a local
     * block census, this never reports blocks hidden behind another block.
     * Columns are inspected nearest-first and only already-loaded chunks are used.
     */
    static List<Observation> nearbyVisibleBlocks(Player player, int radius, int limit) {
        List<Observation> visible = new ArrayList<>();
        if (player == null || !player.isOnline() || radius < 1 || limit < 1) return visible;
        World world = player.getWorld();
        Location origin = player.getLocation();
        Location eye = player.getEyeLocation();

        List<int[]> columns = new ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (dx * dx + dz * dz > radius * radius) continue;
                columns.add(new int[]{origin.getBlockX() + dx, origin.getBlockZ() + dz,
                        dx * dx + dz * dz});
            }
        }
        columns.sort(Comparator.comparingInt(column -> column[2]));

        int eyeY = origin.getBlockY();
        int[] verticalOffsets = {0, -1, 1, -2, 2, -3, 3, 4, -4, 5};
        int inspected = 0;
        final int inspectionBudget = Math.max(240, Math.min(480, radius * radius * 6));
        for (int[] column : columns) {
            int x = column[0];
            int z = column[1];
            if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
            for (int offset : verticalOffsets) {
                if (inspected >= inspectionBudget || visible.size() >= limit) break;
                int y = eyeY + offset;
                if (y < world.getMinHeight() || y >= world.getMaxHeight()) continue;
                Material type = world.getBlockAt(x, y, z).getType();
                if (type.isAir() || (!type.isSolid() && type != Material.WATER && type != Material.LAVA)) continue;
                inspected++;
                Block block = world.getBlockAt(x, y, z);
                double distance = Math.sqrt(eye.distanceSquared(
                        new Location(world, x + 0.5, y + 0.5, z + 0.5)));
                if (distance <= radius && canSee(eye, block, radius, false)) {
                    visible.add(new Observation(type, block.getLocation(), distance));
                }
            }
            if (inspected >= inspectionBudget || visible.size() >= limit) break;
        }
        visible.sort(Comparator.comparingDouble(Observation::distance));
        return visible;
    }

    static String visibleBlockSummary(Player player, int radius, int limit) {
        List<Observation> visible = nearbyVisibleBlocks(player, radius, limit);
        if (visible.isEmpty()) return "в прямой видимости нет различимых твёрдых блоков";
        return "видимые блоки (без обзора сквозь стены): " + visible.stream()
                .map(item -> russianName(item.material()) + " в "
                        + item.location().getBlockX() + ","
                        + item.location().getBlockY() + ","
                        + item.location().getBlockZ())
                .collect(java.util.stream.Collectors.joining("; "));
    }

    static List<Observation> nearbyVisible(Player player, int radius, int limit) {
        return nearbyVisible(player, radius, limit, false);
    }

    static List<Observation> nearbyVisible(Player player, int radius, int limit,
                                           boolean leavesTransparent) {
        List<Observation> visible = new ArrayList<>();
        if (player == null || !player.isOnline() || radius < 1 || limit < 1) return visible;
        World world = player.getWorld();
        Location origin = player.getLocation();
        Location eye = player.getEyeLocation();
        int minX = origin.getBlockX() - radius;
        int maxX = origin.getBlockX() + radius;
        int minZ = origin.getBlockZ() - radius;
        int maxZ = origin.getBlockZ() + radius;
        int minY = Math.max(world.getMinHeight(), origin.getBlockY() - 4);
        int maxY = Math.min(world.getMaxHeight() - 2,
                origin.getBlockY() + (leavesTransparent ? 12 : 5));

        // Limit the number of expensive ray tests per chat observation.
        int inspected = 0;
        for (int x = minX; x <= maxX && inspected < 900; x++) {
            for (int z = minZ; z <= maxZ && inspected < 900; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = minY; y <= maxY && inspected < 900; y++) {
                    Material type = world.getBlockAt(x, y, z).getType();
                    if (!isInteresting(type)) continue;
                    inspected++;
                    Block block = world.getBlockAt(x, y, z);
                    Location center = block.getLocation().add(0.5, 0.5, 0.5);
                    double distance = Math.sqrt(eye.distanceSquared(center));
                    if (distance > radius || !canSee(eye, block, radius, leavesTransparent)) continue;
                    visible.add(new Observation(type, block.getLocation(), distance));
                }
            }
        }
        visible.sort(Comparator.comparingDouble(Observation::distance));
        if (visible.size() > limit) return new ArrayList<>(visible.subList(0, limit));
        return visible;
    }

    /**
     * Compact local block census for the agent's own situational report.
     * The scan is intentionally small and skips unloaded chunks.
     */
    static String nearbyBlockCounts(Player player, int radius, int below, int above, int limit) {
        if (player == null || !player.isOnline()) return "окружающие блоки не определены";
        World world = player.getWorld();
        Location origin = player.getLocation();
        Map<Material, Integer> counts = new HashMap<>();
        int scanned = 0;
        for (int x = origin.getBlockX() - radius; x <= origin.getBlockX() + radius; x++) {
            for (int z = origin.getBlockZ() - radius; z <= origin.getBlockZ() + radius; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = Math.max(world.getMinHeight(), origin.getBlockY() - below);
                     y <= Math.min(world.getMaxHeight() - 1, origin.getBlockY() + above); y++) {
                    Material material = world.getBlockAt(x, y, z).getType();
                    if (material.isAir()) continue;
                    counts.merge(material, 1, Integer::sum);
                    scanned++;
                }
            }
        }
        if (counts.isEmpty()) return "рядом нет обнаруженных твёрдых блоков";
        String summary = counts.entrySet().stream()
                .sorted(Map.Entry.<Material, Integer>comparingByValue().reversed())
                .limit(Math.max(1, limit))
                .map(entry -> russianName(entry.getKey()) + " ×" + entry.getValue())
                .collect(java.util.stream.Collectors.joining(", "));
        return "локальный обзор (" + scanned + " блоков): " + summary;
    }

    static boolean isTransparentForVision(Material material) {
        String name = material.name();
        if (name.equals("GLASS") || name.equals("GLASS_PANE")) return true;
        if (name.endsWith("_STAINED_GLASS") || name.endsWith("_STAINED_GLASS_PANE")) return true;
        if (name.endsWith("_FENCE") && !name.equals("NETHER_BRICK_FENCE")) return true;
        return name.endsWith("_FENCE_GATE") && !name.equals("NETHER_BRICK_FENCE_GATE");
    }

    static String russianName(Material material) {
        String name = material.name();
        String wood = woodType(name);
        if (wood != null) {
            String base = name.startsWith("STRIPPED_") ? name.substring("STRIPPED_".length()) : name;
            if (base.endsWith("_LOG")) return "бревно " + wood;
            if (base.endsWith("_STEM")) return "стебель " + wood;
            if (base.endsWith("_WOOD") || base.endsWith("_HYPHAE")) return "древесина " + wood;
            if (base.endsWith("_PLANKS")) return "доски " + wood;
            if (base.endsWith("_LEAVES")) return "листва " + wood;
            if (base.endsWith("_FENCE_GATE")) return "калитка из древесины " + wood;
            if (base.endsWith("_FENCE")) return "забор из древесины " + wood;
            if (base.endsWith("_STAIRS")) return "ступени из древесины " + wood;
            if (base.endsWith("_SLAB")) return "плита из древесины " + wood;
            if (base.endsWith("_DOOR")) return "дверь из древесины " + wood;
            if (base.endsWith("_TRAPDOOR")) return "люк из древесины " + wood;
            if (base.endsWith("_BUTTON")) return "деревянная кнопка (" + wood + ")";
            if (base.endsWith("_PRESSURE_PLATE")) return "деревянная нажимная плита (" + wood + ")";
        }
        String toolName = russianToolName(name);
        if (toolName != null) return toolName;
        if (name.endsWith("_ORE")) {
            if (name.contains("COAL")) return "угольная руда";
            if (name.contains("IRON")) return "железная руда";
            if (name.contains("GOLD")) return "золотая руда";
            if (name.contains("COPPER")) return "медная руда";
            if (name.contains("DIAMOND")) return "алмазная руда";
            if (name.contains("EMERALD")) return "изумрудная руда";
            if (name.contains("LAPIS")) return "лазуритовая руда";
            if (name.contains("REDSTONE")) return "редстоуновая руда";
        }
        return switch (name) {
            case "AIR", "CAVE_AIR", "VOID_AIR" -> "воздух";
            case "STONE" -> "камень";
            case "DEEPSLATE" -> "глубинный сланец";
            case "COBBLESTONE" -> "булыжник";
            case "DIRT" -> "земля";
            case "GRASS_BLOCK" -> "блок травы";
            case "SAND" -> "песок";
            case "GRAVEL" -> "гравий";
            case "WATER" -> "вода";
            case "LAVA" -> "лава";
            case "CHEST" -> "сундук";
            case "TRAPPED_CHEST" -> "сундук-ловушка";
            case "BARREL" -> "бочка";
            case "CRAFTING_TABLE" -> "верстак";
            case "FURNACE" -> "печь";
            case "BLAST_FURNACE" -> "плавильная печь";
            case "SMOKER" -> "коптильня";
            case "SMITHING_TABLE" -> "кузнечный стол";
            case "ENCHANTING_TABLE" -> "стол зачарований";
            case "BREWING_STAND" -> "варочная стойка";
            case "STONECUTTER" -> "камнерез";
            case "GRINDSTONE" -> "точило";
            case "COMPOSTER" -> "компостер";
            case "BEE_NEST" -> "пчелиное гнездо";
            case "BEEHIVE" -> "улей";
            case "FARMLAND" -> "грядка";
            case "WHEAT" -> "пшеница";
            case "CARROTS" -> "морковь";
            case "POTATOES" -> "картофель";
            case "BEETROOTS" -> "свёкла";
            case "NETHER_WART" -> "адский нарост";
            case "COCOA" -> "какао";
            case "PUMPKIN_STEM" -> "стебель тыквы";
            case "MELON_STEM" -> "стебель арбуза";
            case "SWEET_BERRY_BUSH" -> "куст сладких ягод";
            case "PISTON" -> "поршень";
            case "OBSERVER" -> "наблюдатель";
            case "REPEATER" -> "повторитель";
            case "REDSTONE_BLOCK" -> "блок редстоуна";
            case "TORCH" -> "факел";
            case "GLASS" -> "стекло";
            case "GLASS_PANE" -> "стеклянная панель";
            case "COAL_ORE", "DEEPSLATE_COAL_ORE" -> "угольная руда";
            case "IRON_ORE", "DEEPSLATE_IRON_ORE" -> "железная руда";
            case "GOLD_ORE", "DEEPSLATE_GOLD_ORE" -> "золотая руда";
            case "DIAMOND_ORE", "DEEPSLATE_DIAMOND_ORE" -> "алмазная руда";
            case "BAMBOO_BLOCK" -> "блок бамбука";
            case "STICK" -> "палка";
            case "IRON_INGOT" -> "железный слиток";
            case "GOLD_INGOT" -> "золотой слиток";
            case "COPPER_INGOT" -> "медный слиток";
            case "RAW_IRON" -> "необработанное железо";
            case "RAW_GOLD" -> "необработанное золото";
            case "RAW_COPPER" -> "необработанная медь";
            case "REDSTONE" -> "редстоуновая пыль";
            case "COAL" -> "уголь";
            case "CHARCOAL" -> "древесный уголь";
            case "DIAMOND" -> "алмаз";
            case "EMERALD" -> "изумруд";
            case "WHITE_BED", "RED_BED", "BLUE_BED", "BLACK_BED", "BROWN_BED",
                    "CYAN_BED", "GRAY_BED", "GREEN_BED", "LIGHT_BLUE_BED", "LIGHT_GRAY_BED",
                    "LIME_BED", "MAGENTA_BED", "ORANGE_BED", "PINK_BED", "PURPLE_BED",
                    "YELLOW_BED" -> "кровать";
            case "OAK_LOG" -> "дубовое бревно";
            case "SPRUCE_LOG" -> "еловое бревно";
            case "BIRCH_LOG" -> "берёзовое бревно";
            case "JUNGLE_LOG" -> "бревно тропического дерева";
            case "ACACIA_LOG" -> "акациевое бревно";
            case "DARK_OAK_LOG" -> "бревно тёмного дуба";
            case "MANGROVE_LOG" -> "мангровое бревно";
            case "CHERRY_LOG" -> "вишнёвое бревно";
            default -> name.toLowerCase(Locale.ROOT).replace('_', ' ');
        };
    }

    private static String russianToolName(String name) {
        String[] suffixes = {"PICKAXE", "AXE", "SWORD", "SHOVEL", "HOE"};
        String[] russianSuffixes = {"кирка", "топор", "меч", "лопата", "мотыга"};
        for (int i = 0; i < suffixes.length; i++) {
            String suffix = "_" + suffixes[i];
            if (!name.endsWith(suffix)) continue;
            String tier = name.substring(0, name.length() - suffix.length());
            String russianTier = switch (tier) {
                case "WOODEN" -> "деревянная";
                case "STONE" -> "каменная";
                case "IRON" -> "железная";
                case "GOLDEN" -> "золотая";
                case "DIAMOND" -> "алмазная";
                case "NETHERITE" -> "незеритовая";
                default -> null;
            };
            if (russianTier == null) return null;
            return russianTier + " " + russianSuffixes[i];
        }
        return null;
    }

    private static String woodType(String name) {
        String normalized = name.startsWith("STRIPPED_")
                ? name.substring("STRIPPED_".length()) : name;
        if (!(normalized.endsWith("_LOG") || normalized.endsWith("_WOOD")
                || normalized.endsWith("_STEM") || normalized.endsWith("_HYPHAE")
                || normalized.endsWith("_PLANKS")
                || normalized.endsWith("_LEAVES") || normalized.endsWith("_FENCE")
                || normalized.endsWith("_FENCE_GATE") || normalized.endsWith("_STAIRS")
                || normalized.endsWith("_SLAB") || normalized.endsWith("_DOOR")
                || normalized.endsWith("_TRAPDOOR") || normalized.endsWith("_BUTTON")
                || normalized.endsWith("_PRESSURE_PLATE"))) return null;
        if (normalized.startsWith("OAK_")) return "дуба";
        if (normalized.startsWith("SPRUCE_")) return "ели";
        if (normalized.startsWith("BIRCH_")) return "берёзы";
        if (normalized.startsWith("JUNGLE_")) return "тропического дерева";
        if (normalized.startsWith("ACACIA_")) return "акации";
        if (normalized.startsWith("DARK_OAK_")) return "тёмного дуба";
        if (normalized.startsWith("MANGROVE_")) return "мангрового дерева";
        if (normalized.startsWith("CHERRY_")) return "вишни";
        if (normalized.startsWith("BAMBOO_")) return "бамбука";
        if (normalized.startsWith("CRIMSON_")) return "багрового дерева";
        if (normalized.startsWith("WARPED_")) return "искажённого дерева";
        return null;
    }

    private static boolean sameBlock(Block first, Block second) {
        return first.getWorld() == second.getWorld()
                && first.getX() == second.getX()
                && first.getY() == second.getY()
                && first.getZ() == second.getZ();
    }

    private static boolean isInteresting(Material material) {
        String name = material.name();
        return name.endsWith("_LOG") || name.endsWith("_WOOD")
                || name.endsWith("_STEM") || name.endsWith("_HYPHAE")
                || name.endsWith("_ORE") || name.equals("ANCIENT_DEBRIS")
                || name.equals("BAMBOO_BLOCK") || name.equals("WATER") || name.equals("LAVA")
                || name.equals("CHEST") || name.equals("TRAPPED_CHEST") || name.equals("BARREL")
                || name.endsWith("_SHULKER_BOX")
                || name.equals("CRAFTING_TABLE") || name.equals("FURNACE")
                || name.equals("BLAST_FURNACE") || name.equals("SMOKER")
                || name.equals("ANVIL") || name.equals("CHIPPED_ANVIL") || name.equals("DAMAGED_ANVIL")
                || name.equals("SMITHING_TABLE") || name.equals("ENCHANTING_TABLE")
                || name.equals("BREWING_STAND") || name.equals("STONECUTTER")
                || name.equals("GRINDSTONE") || name.equals("COMPOSTER")
                || name.equals("BEE_NEST") || name.equals("BEEHIVE")
                || name.equals("FARMLAND") || name.equals("TORCH") || name.endsWith("_BED")
                || name.equals("WHEAT") || name.equals("CARROTS") || name.equals("POTATOES")
                || name.equals("BEETROOTS") || name.equals("NETHER_WART")
                || name.equals("COCOA") || name.equals("PUMPKIN_STEM") || name.equals("MELON_STEM")
                || name.equals("SWEET_BERRY_BUSH") || name.equals("SUGAR_CANE")
                || name.equals("BAMBOO") || name.equals("CACTUS")
                || name.equals("PISTON") || name.equals("STICKY_PISTON") || name.equals("OBSERVER")
                || name.equals("REPEATER") || name.equals("COMPARATOR") || name.equals("REDSTONE_WIRE")
                || name.equals("REDSTONE_BLOCK") || name.equals("REDSTONE_TORCH")
                || name.equals("LEVER") || name.endsWith("_BUTTON") || name.endsWith("_PRESSURE_PLATE")
                || name.endsWith("_DOOR") || name.endsWith("_TRAPDOOR") || name.endsWith("_FENCE_GATE")
                || name.equals("HOPPER") || name.equals("DISPENSER") || name.equals("DROPPER")
                || name.equals("TARGET") || name.endsWith("_RAIL")
                || name.equals("CAMPFIRE") || name.equals("SOUL_CAMPFIRE")
                || name.equals("LECTERN") || name.equals("JUKEBOX") || name.equals("BELL")
                || name.equals("RESPAWN_ANCHOR") || name.equals("LODESTONE");
    }
}
