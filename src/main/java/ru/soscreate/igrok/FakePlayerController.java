package ru.soscreate.igrok;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.destroystokyo.paper.profile.ProfileProperty;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.protocol.PacketFlow;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.network.CommonListenerCookie;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.configuration.file.YamlConfiguration;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

final class FakePlayerController {
    private final IgrokPlugin plugin;
    private IgrokServerPlayer bot;
    private EmbeddedChannel fakeChannel;
    private List<ProfileProperty> skinProperties = List.of();

    FakePlayerController(IgrokPlugin plugin) {
        this.plugin = plugin;
    }

    boolean isSpawned() { return bot != null && !bot.isRemoved(); }
    // Death can mark the entity removed before PlayerDeathEvent is dispatched.
    // Keep identity detection independent from its live-world status.
    boolean isBot(Player player) { return bot != null && player != null && player.getUniqueId().equals(bot.getUUID()); }
    Location location() { return isSpawned() ? bot.getBukkitEntity().getLocation().clone() : null; }
    Player bukkitPlayer() { return isSpawned() ? bot.getBukkitEntity() : null; }

    void setSkinProperties(Collection<ProfileProperty> properties) {
        if (properties == null || properties.isEmpty()) {
            skinProperties = List.of();
            return;
        }
        skinProperties = properties.stream()
                .filter(property -> "textures".equals(property.getName()))
                .filter(property -> property.getValue() != null && !property.getValue().isBlank())
                .filter(property -> property.getSignature() != null && !property.getSignature().isBlank())
                .toList();
    }

    boolean spawn(Location location, String configuredName) {
        if (isSpawned()) return true;
        String name = configuredName == null || configuredName.isBlank() ? "Igrok" : configuredName.trim();
        if (!name.matches("[A-Za-z0-9_]{3,16}")) {
            plugin.getLogger().severe("bot-name must contain 3-16 English letters, digits or underscores.");
            return false;
        }
        if (Bukkit.getPlayerExact(name) != null) {
            plugin.getLogger().severe("A real player already uses the bot name " + name);
            return false;
        }
        IgrokServerPlayer created = null;
        EmbeddedChannel channel = null;
        try {
            MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
            ServerLevel level = ((CraftWorld) location.getWorld()).getHandle();
            UUID uuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
            GameProfile profile = new GameProfile(uuid, name);
            // Preserve the official signed textures property for the normal player model.
            for (ProfileProperty skin : skinProperties) {
                profile.getProperties().put("textures",
                        new Property("textures", skin.getValue(), skin.getSignature()));
            }

            ClientInformation defaults = ClientInformation.createDefault();
            int playerChunkRadius = configuredPlayerChunkRadius();
            // PlayerList initially attaches a joining player at the world's default
            // spawn. Register with a small temporary client radius, then restore the
            // requested five-chunk profile only after teleporting to Igrok's real spot.
            ClientInformation registrationClientInfo = new ClientInformation(
                    defaults.language(), 2, defaults.chatVisibility(), defaults.chatColors(),
                    defaults.modelCustomisation(), defaults.mainHand(), defaults.textFilteringEnabled(),
                    defaults.allowsListing(), defaults.particleStatus());
            ClientInformation playerClientInfo = new ClientInformation(
                    defaults.language(), playerChunkRadius, defaults.chatVisibility(), defaults.chatColors(),
                    defaults.modelCustomisation(), defaults.mainHand(), defaults.textFilteringEnabled(),
                    defaults.allowsListing(), defaults.particleStatus());
            CommonListenerCookie cookie = new CommonListenerCookie(profile, 0, registrationClientInfo, false);

            Connection networkConnection = new Connection(PacketFlow.SERVERBOUND);
            // PlayerList.placeNewPlayer expects an active channel. A bare Connection has
            // no channel and crashes in setupInboundProtocol. EmbeddedChannel provides
            // a local, socket-free channel for this server-side fake player.
            // Paper 1.21.4 casts the connection's remote address to
            // InetSocketAddress while handling disconnects. Netty's default
            // EmbeddedChannel exposes EmbeddedSocketAddress and crashes shutdown.
            // Keep the channel fully embedded/offline, but provide ordinary
            // loopback socket addresses for Paper's connection diagnostics.
            channel = new EmbeddedChannel(networkConnection) {
                @Override
                protected java.net.SocketAddress localAddress0() {
                    return new java.net.InetSocketAddress("127.0.0.1", 0);
                }

                @Override
                protected java.net.SocketAddress remoteAddress0() {
                    return new java.net.InetSocketAddress("127.0.0.1", 25565);
                }
            };
            // Configure the same five-chunk client view as an ordinary player before
            // registration, because PlayerList immediately creates chunk tickets.
            created = new IgrokServerPlayer(server, level, profile, networkConnection, registrationClientInfo);
            created.setPos(location.getX(), location.getY(), location.getZ());
            created.setYRot(location.getYaw());
            created.setXRot(location.getPitch());
            created.setYHeadRot(location.getYaw());

            // PlayerList.placeNewPlayer briefly registers a new offline player at the
            // world's default spawn before the saved NPC location is restored. Keep this
            // transient registration radius small: otherwise Paper requests a full
            // five-chunk square around the unrelated world spawn and can touch old,
            // height-incompatible region data there. The client profile itself remains
            // configured for five chunks; the final five-chunk tracker is applied below.
            Player bukkitBot = created.getBukkitEntity();
            applyPlayerChunkDistances(bukkitBot, playerChunkRadius);
            server.getPlayerList().placeNewPlayer(networkConnection, created, cookie);
            created.restoreFakeListener();
            // Move the registered player to its validated destination before expanding
            // its chunk tracker. This prevents the temporary world-spawn area from being
            // queued at the full player view distance.
            if (!created.teleportTo(level, location.getX(), location.getY(), location.getZ(),
                    java.util.Set.of(), location.getYaw(), location.getPitch(), false)) {
                throw new IllegalStateException("Paper refused the validated Igrok spawn position");
            }
            // Update both the client's requested radius and Paper's per-player
            // tracking distances after the destination has been installed.
            created.updateOptions(playerClientInfo);
            // PlayerList may replace/rebind the Bukkit wrapper while registering the
            // embedded ServerPlayer. Always apply Paper's per-player tracker settings
            // through the wrapper obtained after registration.
            bukkitBot = created.getBukkitEntity();
            applyPlayerChunkDistances(bukkitBot, playerChunkRadius);
            // Ordinary survival identity: no operator, creative mode, invulnerability or starter kit.
            bukkitBot.setOp(false);
            bukkitBot.setGameMode(GameMode.SURVIVAL);
            bukkitBot.setInvulnerable(false);
            bukkitBot.setAllowFlight(false);
            bukkitBot.setCanPickupItems(true);
            bukkitBot.setCollidable(true);
            created.setHealth(created.getMaxHealth());

            if (!loadInventory(bukkitBot)) {
                bukkitBot.getInventory().clear();
                bukkitBot.setHealth(bukkitBot.getMaxHealth());
                bukkitBot.setFoodLevel(20);
                bukkitBot.setSaturation(5.0F);
                bukkitBot.setExhaustion(0.0F);
                bukkitBot.setLevel(0);
                bukkitBot.setExp(0.0F);
            }

            bot = created;
            fakeChannel = channel;
            plugin.getLogger().info("Igrok spawned at " + location.getWorld().getName()
                    + " " + location.getBlockX() + " " + location.getBlockY() + " " + location.getBlockZ()
                    + " [client-view=" + bukkitBot.getClientViewDistance()
                    + ", view=" + bukkitBot.getViewDistance()
                    + ", send-view=" + bukkitBot.getSendViewDistance()
                    + ", simulation=" + bukkitBot.getSimulationDistance()
                    + ", skin=" + (skinProperties.isEmpty() ? "default" : "custom") + "]");
            return true;
        } catch (Throwable error) {
            // PlayerList.placeNewPlayer may have registered the entity before a later
            // initialization step fails. Always undo a partial spawn to avoid leaving
            // an invisible/orphaned player in the server player list.
            if (created != null && !created.isRemoved()) {
                try {
                    created.connection.onDisconnect(
                            new DisconnectionDetails(Component.literal("Igrok spawn failed")));
                } catch (Throwable cleanupError) {
                    plugin.getLogger().warning("Could not clean up partial Igrok spawn: "
                            + cleanupError.getMessage());
                    try {
                        created.remove(net.minecraft.world.entity.Entity.RemovalReason.DISCARDED);
                    } catch (Throwable ignored) { }
                }
            }
            if (channel != null) {
                try { channel.finishAndReleaseAll(); }
                catch (Throwable cleanupError) {
                    plugin.getLogger().warning("Could not close failed Igrok channel: " + cleanupError.getMessage());
                }
            }
            plugin.getLogger().severe("Could not spawn Igrok: " + error.getMessage());
            error.printStackTrace();
            return false;
        }
    }

    private int configuredPlayerChunkRadius() {
        return Math.max(5, Math.min(12,
                plugin.getConfig().getInt("chunks.player-view-distance", 5)));
    }

    private void applyPlayerChunkDistances(Player player, int radius) {
        int safeRadius = Math.max(2, Math.min(12, radius));
        player.setViewDistance(safeRadius);
        player.setSendViewDistance(safeRadius);
        player.setSimulationDistance(safeRadius);
    }

    void saveInventory() {
        Player player = bukkitPlayer();
        if (player == null) return;
        File file = new File(plugin.getDataFolder(), "bot-inventory.yml");
        File temporary = new File(plugin.getDataFolder(), "bot-inventory.yml.tmp");
        YamlConfiguration yaml = new YamlConfiguration();
        PlayerInventory inventory = player.getInventory();
        yaml.set("storage", Arrays.asList(inventory.getStorageContents()));
        yaml.set("armor", Arrays.asList(inventory.getArmorContents()));
        yaml.set("extra", Arrays.asList(inventory.getExtraContents()));
        boolean dead = player.isDead() || player.getHealth() <= 0.0;
        // Persist the vanilla death result, not a stale pre-death inventory or zero HP.
        yaml.set("health", dead ? player.getMaxHealth() : player.getHealth());
        yaml.set("food", dead ? 20 : player.getFoodLevel());
        yaml.set("saturation", dead ? 5.0F : player.getSaturation());
        yaml.set("level", dead ? 0 : player.getLevel());
        yaml.set("exp", dead ? 0.0F : player.getExp());
        try {
            if (!plugin.getDataFolder().exists() && !plugin.getDataFolder().mkdirs()) return;
            yaml.save(temporary);
            try {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException error) {
            plugin.getLogger().warning("Could not save Igrok inventory: " + error.getMessage());
        }
    }

    private boolean loadInventory(Player player) {
        File file = new File(plugin.getDataFolder(), "bot-inventory.yml");
        if (!file.isFile()) return false;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        PlayerInventory inventory = player.getInventory();
        setItems(inventory.getStorageContents().length, yaml.getList("storage"), inventory::setStorageContents);
        setItems(inventory.getArmorContents().length, yaml.getList("armor"), inventory::setArmorContents);
        setItems(inventory.getExtraContents().length, yaml.getList("extra"), inventory::setExtraContents);
        player.setHealth(Math.max(1.0, Math.min(player.getMaxHealth(), yaml.getDouble("health", player.getMaxHealth()))));
        player.setFoodLevel(Math.max(0, Math.min(20, yaml.getInt("food", 20))));
        player.setSaturation(Math.max(0.0F, Math.min(20.0F, (float) yaml.getDouble("saturation", 5.0))));
        player.setLevel(Math.max(0, yaml.getInt("level", 0)));
        player.setExp(Math.max(0.0F, Math.min(1.0F, (float) yaml.getDouble("exp", 0.0))));
        return true;
    }

    private void setItems(int size, List<?> saved, java.util.function.Consumer<ItemStack[]> setter) {
        if (saved == null) return;
        ItemStack[] contents = new ItemStack[size];
        for (int i = 0; i < Math.min(size, saved.size()); i++) {
            Object item = saved.get(i);
            if (item instanceof ItemStack stack) contents[i] = stack.clone();
        }
        setter.accept(contents);
    }

    /**
     * Removes the fake player through Paper's authoritative PlayerList path.
     *
     * A dead ServerPlayer may already have isRemoved() == true while its profile
     * is still registered in PlayerList. Skipping it and clearing our reference
     * leaves the name/UUID occupied forever, so the watchdog can never respawn it.
     * Keep the reference until PlayerList no longer returns this exact player.
     */
    boolean remove() {
        saveInventory();
        IgrokServerPlayer current = bot;
        if (current == null) {
            closeFakeChannel();
            return true;
        }

        String name = current.getGameProfile().getName();
        try {
            Player registered = Bukkit.getPlayerExact(name);
            boolean sameRegisteredPlayer = registered instanceof org.bukkit.craftbukkit.entity.CraftPlayer craft
                    && craft.getHandle() == current;
            if (sameRegisteredPlayer) {
                // Mark first: closing the embedded channel after PlayerList.remove()
                // must not invoke a second disconnect/removal and retire the scheduler twice.
                current.markDisconnectHandled();
                MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
                server.getPlayerList().remove(current);
            } else if (!current.isRemoved()) {
                // Recovery for a partially registered player that is no longer in
                // PlayerList but still has a live entity connection.
                current.connection.onDisconnect(new DisconnectionDetails(Component.literal("Igrok removed")));
            }
        } catch (Throwable error) {
            plugin.getLogger().warning("Could not remove Igrok from Paper PlayerList: " + error.getMessage());
        }

        Player remaining = Bukkit.getPlayerExact(name);
        boolean samePlayerStillRegistered = remaining instanceof org.bukkit.craftbukkit.entity.CraftPlayer craft
                && craft.getHandle() == current;
        if (samePlayerStillRegistered) {
            plugin.getLogger().warning("Igrok is still present in Paper PlayerList after cleanup; retaining its handle for the next watchdog retry.");
            closeFakeChannel();
            return false;
        }

        bot = null;
        closeFakeChannel();
        plugin.getLogger().info("[IgrokAI] PLAYERLIST_REMOVE_OK name=" + name);
        return true;
    }

    private void closeFakeChannel() {
        EmbeddedChannel channel = fakeChannel;
        fakeChannel = null;
        if (channel == null) return;
        try {
            channel.finishAndReleaseAll();
        } catch (Throwable error) {
            plugin.getLogger().warning("Could not close Igrok channel: " + error.getMessage());
        }
    }
}
