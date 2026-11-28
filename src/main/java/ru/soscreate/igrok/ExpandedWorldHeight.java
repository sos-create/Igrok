package ru.soscreate.igrok;

import ca.spottedleaf.moonrise.patches.starlight.light.StarLightInterface;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldInitEvent;

import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Restores the existing NewCart-compatible Overworld dimension height before
 * Paper reads region chunk sections. The old world contains 31 vertical
 * sections (-176..319); loading those chunks as a vanilla 24-section world
 * causes ChunkAccess.getOrCreateOffsetList to fail with index 24.
 *
 * This is intentionally registered during the STARTUP plugin phase.
 */
final class ExpandedWorldHeight implements Listener {
    private static final Map<String, Field> FIELDS = new ConcurrentHashMap<>();

    private final IgrokPlugin plugin;
    private final boolean enabled;
    private final String worldName;
    private final int minY;
    private final int height;
    private final int logicalHeight;

    ExpandedWorldHeight(IgrokPlugin plugin) {
        this.plugin = plugin;
        this.enabled = plugin.getConfig().getBoolean("world-height.enabled", true);
        this.worldName = plugin.getConfig().getString("world-height.world", "world").trim();
        this.minY = plugin.getConfig().getInt("world-height.min-y", -176);
        this.height = plugin.getConfig().getInt("world-height.height", 496);
        this.logicalHeight = plugin.getConfig().getInt("world-height.logical-height", 384);
    }

    void register() {
        if (!enabled) {
            plugin.getLogger().warning("[Igrok] Expanded world-height adapter is disabled in config.yml. "
                    + "Do not load an existing expanded-height world without its height handler.");
            return;
        }
        if (!"1.21.4".equals(Bukkit.getMinecraftVersion())) {
            plugin.getLogger().severe("[Igrok] Expanded world-height adapter requires Minecraft 1.21.4; "
                    + "detected " + Bukkit.getMinecraftVersion() + ". It was not registered.");
            return;
        }
        if (worldName.isBlank() || (minY & 15) != 0 || height <= 0 || (height & 15) != 0
                || logicalHeight <= 0 || logicalHeight > height || minY + height != 320) {
            plugin.getLogger().severe("[Igrok] Invalid world-height settings. Required values must be "
                    + "section-aligned and keep the original top at Y=319. No height change was applied.");
            return;
        }

        Bukkit.getPluginManager().registerEvents(this, plugin);
        plugin.getLogger().info("[Igrok] Expanded world-height adapter registered for world '" + worldName
                + "' (minY=" + minY + ", maxY=" + (minY + height) + ", logicalHeight=" + logicalHeight
                + "); it will run before chunk data is read.");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onWorldInit(WorldInitEvent event) {
        World world = event.getWorld();
        if (!world.getName().equals(worldName)) return;

        try {
            apply(world);
        } catch (Throwable error) {
            plugin.getLogger().severe("[Igrok] CRITICAL: could not restore expanded world height for '"
                    + worldName + "'. Do not continue opening this world; its saved chunks may be damaged. "
                    + error.getClass().getSimpleName() + ": " + error.getMessage());
            throw new IllegalStateException("Igrok could not restore the saved world height", error);
        }
    }

    private void apply(World world) throws ReflectiveOperationException {
        if (world.getMinHeight() == minY && world.getMaxHeight() == minY + height) {
            plugin.getLogger().info("[Igrok] Expanded world height already active: " + world.getName()
                    + " minY=" + world.getMinHeight() + " maxY=" + world.getMaxHeight()
                    + " (logicalHeight=" + logicalHeight + ").");
            return;
        }

        ServerLevel level = ((CraftWorld) world).getHandle();
        Holder<DimensionType> previousHolder = level.dimensionTypeRegistration();
        DimensionType previous = previousHolder.value();
        DimensionType expanded = new DimensionType(
                previous.fixedTime(), previous.hasSkyLight(), previous.hasCeiling(),
                previous.ultraWarm(), previous.natural(), previous.coordinateScale(),
                previous.bedWorks(), previous.respawnAnchorWorks(),
                minY, height, logicalHeight,
                previous.infiniburn(), previous.effectsLocation(),
                previous.ambientLight(), previous.monsterSettings()
        );

        @SuppressWarnings("unchecked")
        MappedRegistry<DimensionType> registry = (MappedRegistry<DimensionType>)
                MinecraftServer.getServer().registryAccess()
                        .lookup(Registries.DIMENSION_TYPE).orElseThrow();
        String dimensionName = world.getName().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9/._-]", "_");
        ResourceKey<DimensionType> dimensionKey = ResourceKey.create(
                Registries.DIMENSION_TYPE,
                ResourceLocation.fromNamespaceAndPath("customworldheight", dimensionName)
        );

        Holder<DimensionType> holder;
        setField(MappedRegistry.class, "frozen", registry, false);
        try {
            setField(MappedRegistry.class, "unregisteredIntrusiveHolders", registry, new IdentityHashMap<>());
            registry.createIntrusiveHolder(expanded);
            holder = registry.register(dimensionKey, expanded, RegistrationInfo.BUILT_IN);
        } finally {
            try {
                setField(MappedRegistry.class, "unregisteredIntrusiveHolders", registry, null);
            } finally {
                setField(MappedRegistry.class, "frozen", registry, true);
            }
        }

        setField(Level.class, "dimensionTypeRegistration", level, holder);

        StarLightInterface light = level.getLightEngine().starlight$getLightEngine();
        int maxY = minY + height - 1;
        int minSectionY = minY >> 4;
        int maxSectionY = maxY >> 4;
        int sectionsCount = maxSectionY - minSectionY + 1;
        setField(Level.class, "minY", level, minY);
        setField(Level.class, "height", level, height);
        setField(Level.class, "maxY", level, maxY);
        setField(Level.class, "minSectionY", level, minSectionY);
        setField(Level.class, "maxSectionY", level, maxSectionY);
        setField(Level.class, "sectionsCount", level, sectionsCount);
        setField(light.getClass(), "minSection", light, minSectionY);
        setField(light.getClass(), "maxSection", light, maxSectionY);
        setField(light.getClass(), "minLightSection", light, minSectionY - 1);
        setField(light.getClass(), "maxLightSection", light, maxSectionY + 1);
        setField(light.getClass(), "lightQueue", light, new StarLightInterface.ServerLightQueue(light));

        if (world.getMinHeight() != minY || world.getMaxHeight() != minY + height) {
            throw new IllegalStateException("Paper reports unexpected height after adapter: min="
                    + world.getMinHeight() + ", max=" + world.getMaxHeight());
        }

        plugin.getLogger().info("[Igrok] Expanded world height applied: " + world.getName()
                + " minY=" + world.getMinHeight() + " maxY=" + world.getMaxHeight()
                + " logicalHeight=" + logicalHeight + " sections=" + sectionsCount + ".");
    }

    private static void setField(Class<?> owner, String name, Object instance, Object value)
            throws ReflectiveOperationException {
        String key = owner.getName() + "#" + name;
        Field field = FIELDS.get(key);
        if (field == null) {
            field = owner.getDeclaredField(name);
            field.setAccessible(true);
            Field previous = FIELDS.putIfAbsent(key, field);
            if (previous != null) field = previous;
        }
        field.set(instance, value);
    }
}
