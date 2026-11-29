package ru.soscreate.igrok;

import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.network.DisconnectionDetails;
import java.util.concurrent.atomic.AtomicBoolean;

/** Fake packet listener: no socket exists, so outgoing packets must not accumulate. */
final class FakeServerGamePacketListener extends ServerGamePacketListenerImpl {
    private final AtomicBoolean disconnectHandled = new AtomicBoolean();
    FakeServerGamePacketListener(MinecraftServer server, Connection connection, ServerPlayer player,
                                 CommonListenerCookie cookie) {
        super(server, connection, player, cookie);
    }

    @Override public void tick() { }

    /**
     * Rebind the actual Connection listener after PlayerList.placeNewPlayer has
     * installed its temporary listener. In 1.21.4 the PLAY protocol is registry-
     * aware, so use the server's RegistryAccess when rebuilding the inbound state.
     */
    void rebindPlayListener() {
        connection.setupInboundProtocol(
                net.minecraft.network.protocol.game.GameProtocols.SERVERBOUND_TEMPLATE.bind(
                        net.minecraft.network.RegistryFriendlyByteBuf.decorator(server.registryAccess())),
                this);
    }

    /** Player death, plugin shutdown and server shutdown can all request disconnect.
     * Retiring the same Paper entity scheduler twice throws Already retired. */
    /** Prevent channel closure from running a second PlayerList removal after direct lifecycle cleanup. */
    void markDisconnectHandled() {
        disconnectHandled.set(true);
    }

    @Override
    public void onDisconnect(DisconnectionDetails details) {
        if (!disconnectHandled.compareAndSet(false, true)) return;
        super.onDisconnect(details);
    }

    @Override
    public void send(Packet<?> packet) { }

    @Override
    public void send(Packet<?> packet, PacketSendListener listener) { }
}
