package fr.theorozier.webstreamer.display;

import fr.theorozier.webstreamer.WebStreamerMod;
import fr.theorozier.webstreamer.jni.NativeLibrary;
import fr.theorozier.webstreamer.protocol.ProtocolVersion;
import fr.theorozier.webstreamer.server.ServerSourceRegistry;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.Block;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtString;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * <p>This static class provides methods to send display block update when editing one,
 * from client to server. Note that the opposite packet from server to client is 
 * implemented natively by the game so we don't need to implement it.</p>
 */
public class DisplayNetworking {
	
	public static final Identifier DISPLAY_BLOCK_UPDATE_PACKET_ID = new Identifier("webstreamer:display_block_update");
	public static final Identifier DISPLAY_PLAYBACK_STATE_PACKET_ID = new Identifier("webstreamer:display_playback_state");
	public static final Identifier SERVER_SOURCES_BROADCAST_PACKET_ID = new Identifier("webstreamer:server_sources_broadcast");
	public static final Identifier REQUEST_SERVER_SOURCES_PACKET_ID = new Identifier("webstreamer:request_server_sources");

	// New protocol channels (additive — old packets still work)
	public static final Identifier HANDSHAKE_PACKET_ID = new Identifier("webstreamer:handshake");

	private static final Map<PlaybackKey, Set<UUID>> PLAYBACK_VIEWERS = new HashMap<>();
	private static final Map<PlaybackKey, Boolean> CLIENT_PLAYBACK_RANGE = new HashMap<>();
	/** Last time the client sent a playback state packet per display (for the self-heal resync). */
	private static final Map<PlaybackKey, Long> CLIENT_PLAYBACK_SENT_AT = new HashMap<>();

	/** Client-side cache of server sources (name → URL list), populated by server broadcasts. */
	private static volatile Map<String, List<String>> clientSourceCache = Map.of();

	/** Whether at least one server-sources broadcast has been received this connection. */
	private static volatile boolean clientSourceCacheReceived = false;

	/** Last on-demand broadcast re-request time (throttle for {@link #requestServerSourcesThrottled()}). */
	private static volatile long lastServerSourcesRequestNanos = 0;
	private static final long SERVER_SOURCES_REQUEST_INTERVAL_NS = 10L * 1_000_000_000L;

	// -----------------------------------------------------------------------
	// Protocol negotiation state
	// -----------------------------------------------------------------------

	/**
	 * Per-player protocol negotiation state on the server side.
	 * Tracks whether a player's client supports the new protobuf protocol.
	 * If the client never sends a handshake (old client), it stays LEGACY.
	 */
	private static final Map<UUID, ProtocolState> PROTOCOL_STATES = new ConcurrentHashMap<>();

	private enum ProtocolState {
		/** Waiting for handshake from client. */
		WAITING,
		/** Client supports protobuf protocol. */
		PROTO,
		/** Client is legacy, use NBT packets. */
		LEGACY
	}

	/**
	 * Check if a player's client supports the new protobuf protocol.
	 * Returns false for old clients that never sent a handshake.
	 */
	public static boolean clientSupportsProtobuf(ServerPlayerEntity player) {
		return PROTOCOL_STATES.getOrDefault(player.getUuid(), ProtocolState.LEGACY) == ProtocolState.PROTO;
	}

	/**
	 * Check if a player's client supports the new protobuf protocol.
	 * Client-side version for checking server capabilities.
	 */
	@Environment(EnvType.CLIENT)
	private static volatile boolean serverSupportsProtobuf = false;

	@Environment(EnvType.CLIENT)
	public static boolean serverSupportsProtobuf() {
		return serverSupportsProtobuf;
	}

	private static PacketByteBuf encodeDisplayUpdatePacket(DisplayBlockEntity blockEntity) {
		PacketByteBuf buf = PacketByteBufs.create();
		buf.writeBlockPos(blockEntity.getPos());
		NbtCompound comp = new NbtCompound();
		blockEntity.writeNbt(comp);
		buf.writeNbt(comp);
		return buf;
	}
	
	private static void decodeDisplayUpdatePacket(PacketByteBuf buf, BiConsumer<BlockPos, NbtCompound> consumer) {
		BlockPos pos = buf.readBlockPos();
		NbtCompound nbt = buf.readNbt();
		consumer.accept(pos, nbt);
	}
	
	/**
	 * Client-side only, send a display update packet to the server.
	 * @param blockEntity The display block entity.
	 */
	@Environment(EnvType.CLIENT)
	public static void sendDisplayUpdate(DisplayBlockEntity blockEntity) {
		ClientPlayNetworking.send(DISPLAY_BLOCK_UPDATE_PACKET_ID, encodeDisplayUpdatePacket(blockEntity));
	}

    @Environment(EnvType.CLIENT)
    public static void sendPlaybackState(DisplayBlockEntity blockEntity, boolean inRange) {
        if (blockEntity.getWorld() == null) {
            return;
        }
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(blockEntity.getPos());
        buf.writeBoolean(inRange);
        ClientPlayNetworking.send(DISPLAY_PLAYBACK_STATE_PACKET_ID, buf);
    }

    // -------------------------------------------------------------------------
    // Server sources cache (client-side, populated by server broadcasts)
    // -------------------------------------------------------------------------

    /**
     * Client-side only, resolve a server source name from the local cache.
     * The cache is populated by {@link #SERVER_SOURCES_BROADCAST_PACKET_ID} packets
     * sent by the server when sources.txt is loaded or reloaded.
     *
     * <p>Lookup is exact first, then case-insensitive: sources.txt names are
     * case-sensitive on the server, but a display configured with different
     * casing (e.g. {@code CyberRepair} vs {@code cyberrepair}) should still
     * resolve instead of staying permanently unresolved.</p>
     *
     * @return The resolved URL list for this source, or {@code null} if not found.
     */
    @Environment(EnvType.CLIENT)
    public static List<String> resolveServerSource(String name) {
        if (name == null) {
            return null;
        }
        Map<String, List<String>> cache = clientSourceCache;
        List<String> exact = cache.get(name.trim());
        if (exact != null) {
            return exact;
        }
        String wanted = name.trim();
        for (Map.Entry<String, List<String>> entry : cache.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(wanted)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** Whether any server-sources broadcast has been received on this connection. */
    @Environment(EnvType.CLIENT)
    public static boolean hasReceivedServerSourcesCache() {
        return clientSourceCacheReceived;
    }

    /** Whether the broadcast cache contains this name (case-insensitive). */
    @Environment(EnvType.CLIENT)
    public static boolean hasServerSourceName(String name) {
        if (name == null) {
            return false;
        }
        String wanted = name.trim();
        for (String key : clientSourceCache.keySet()) {
            if (key.equalsIgnoreCase(wanted)) {
                return true;
            }
        }
        return false;
    }

    /** Snapshot of source names currently in the broadcast cache (for status/debug text). */
    @Environment(EnvType.CLIENT)
    public static List<String> getKnownServerSourceNames() {
        return new ArrayList<>(clientSourceCache.keySet());
    }

    /**
     * Client-side only: ask the server to re-send its sources broadcast.
     * Throttled to once per 10s globally; used when a display cannot resolve
     * its source, so a JOIN broadcast that raced registration (or was sent
     * while the HTTP file server was down, leaving empty lists) self-heals
     * without a rejoin. Safe no-op when not connected.
     */
    @Environment(EnvType.CLIENT)
    public static synchronized void requestServerSourcesThrottled() {
        long now = System.nanoTime();
        if (now - lastServerSourcesRequestNanos < SERVER_SOURCES_REQUEST_INTERVAL_NS) {
            return;
        }
        lastServerSourcesRequestNanos = now;
        try {
            if (ClientPlayNetworking.canSend(REQUEST_SERVER_SOURCES_PACKET_ID)) {
                ClientPlayNetworking.send(REQUEST_SERVER_SOURCES_PACKET_ID, PacketByteBufs.create());
            }
        } catch (Throwable ignored) {
            // Not connected (yet) — the JOIN broadcast will populate the cache.
        }
    }

    /**
     * Client-side only, register the receiver for server sources broadcast packets.
     * Called once from {@link fr.theorozier.webstreamer.WebStreamerClientMod#onInitializeClient()}.
     */
    @Environment(EnvType.CLIENT)
    public static void registerSourcesBroadcastReceiver() {
        ClientPlayNetworking.registerGlobalReceiver(SERVER_SOURCES_BROADCAST_PACKET_ID, (client, handler2, buf, responseSender) -> {
            int count = buf.readVarInt();
            HashMap<String, List<String>> map = new HashMap<>(count);
            for (int i = 0; i < count; i++) {
                String name = buf.readString();
                int listSize = buf.readVarInt();
                ArrayList<String> urls = new ArrayList<>(listSize);
                for (int j = 0; j < listSize; j++) {
                    urls.add(buf.readString());
                }
                map.put(name, urls);
            }
            client.executeSync(() -> {
                clientSourceCache = Collections.unmodifiableMap(map);
                clientSourceCacheReceived = true;
            });
        });
    }

    // -------------------------------------------------------------------------
    // Server-side broadcast methods
    // -------------------------------------------------------------------------

    /**
     * Server-side only, send the full sources map to a single player.
     */
    public static void sendSourcesBroadcast(ServerPlayerEntity player) {
        Map<String, List<String>> rawSources = ServerSourceRegistry.getAll();
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(rawSources.size());
        for (String name : rawSources.keySet()) {
            List<String> urls = ServerSourceRegistry.resolveList(name);
            buf.writeString(name);
            buf.writeVarInt(urls.size());
            for (String url : urls) {
                buf.writeString(url);
            }
        }
        ServerPlayNetworking.send(player, SERVER_SOURCES_BROADCAST_PACKET_ID, buf);
    }

    /**
     * Server-side only, broadcast the full sources map to all connected players.
     * Local paths (starting with /) are resolved to HTTP URLs.
     */
    public static void broadcastSourcesToAll(MinecraftServer server) {
        Map<String, List<String>> rawSources = ServerSourceRegistry.getAll();
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(rawSources.size());
        for (String name : rawSources.keySet()) {
            List<String> urls = ServerSourceRegistry.resolveList(name);
            buf.writeString(name);
            buf.writeVarInt(urls.size());
            for (String url : urls) {
                buf.writeString(url);
            }
        }
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            ServerPlayNetworking.send(player, SERVER_SOURCES_BROADCAST_PACKET_ID, buf);
        }
    }
    
    /**
     * Server-side (integrated or dedicated) display packet receiver.
     */
    public static void registerDisplayUpdateReceiver() {
        ServerPlayNetworking.registerGlobalReceiver(DISPLAY_BLOCK_UPDATE_PACKET_ID, new DisplayUpdateHandler());
        ServerPlayNetworking.registerGlobalReceiver(DISPLAY_PLAYBACK_STATE_PACKET_ID, new PlaybackStateHandler());
        // Register handshake receiver — old clients that don't speak this channel
        // simply never send a packet here, so they stay in LEGACY state.
        ServerPlayNetworking.registerGlobalReceiver(HANDSHAKE_PACKET_ID, new HandshakeHandler());
        // On-demand sources re-broadcast (client self-heal when its cache is
        // missing/stale). Old clients never send this; old servers simply
        // have no receiver and discard the packet.
        ServerPlayNetworking.registerGlobalReceiver(REQUEST_SERVER_SOURCES_PACKET_ID,
                (server, player, handler, buf, responseSender) ->
                        server.executeSync(() -> sendSourcesBroadcast(player)));
    }

    private static class DisplayUpdateHandler implements ServerPlayNetworking.PlayChannelHandler {

        @Override
        public void receive(MinecraftServer server, ServerPlayerEntity player, ServerPlayNetworkHandler handler, PacketByteBuf buf, PacketSender responseSender) {
            decodeDisplayUpdatePacket(buf, (pos, nbt) -> {
                ServerWorld world = player.getServerWorld();
                world.getServer().executeSync(() -> {
                    if (world.getBlockEntity(pos) instanceof DisplayBlockEntity blockEntity) {
                        if (blockEntity.requiresOp() && !player.isCreative()) {
                            return;
                        }
                        blockEntity.readNbt(nbt);
                        blockEntity.markDirty();
                        world.markDirty(pos);
                        world.updateListeners(pos, blockEntity.getCachedState(), blockEntity.getCachedState(), Block.NOTIFY_ALL);
                    }
                });
            });
        }

    }

    private static class PlaybackStateHandler implements ServerPlayNetworking.PlayChannelHandler {

        @Override
        public void receive(MinecraftServer server, ServerPlayerEntity player, ServerPlayNetworkHandler handler, PacketByteBuf buf, PacketSender responseSender) {
            BlockPos pos = buf.readBlockPos();
            boolean inRange = buf.readBoolean();
            ServerWorld world = player.getServerWorld();
            world.getServer().executeSync(() -> handlePlaybackState(world, player, pos, inRange));
        }

    }

    private static void handlePlaybackState(ServerWorld world, ServerPlayerEntity player, BlockPos pos, boolean inRange) {
        PlaybackKey key = new PlaybackKey(world.getRegistryKey(), pos);
        Set<UUID> viewers = PLAYBACK_VIEWERS.computeIfAbsent(key, k -> new HashSet<>());
        boolean hadViewers = !viewers.isEmpty();
        if (inRange) {
            viewers.add(player.getUuid());
        } else {
            viewers.remove(player.getUuid());
        }
        if (viewers.isEmpty()) {
            PLAYBACK_VIEWERS.remove(key);
            if (hadViewers) {
                updatePlaybackPaused(world, pos, true);
            }
        } else if (!hadViewers) {
            updatePlaybackPaused(world, pos, false);
        } else if (inRange) {
            // A viewer was already tracked, but the entity may still be stuck
            // paused (e.g. stale playbackPaused in NBT after a chunk reload or
            // because the client-side toggle raced a server update). Reconcile
            // whenever we receive an in-range report for a paused display.
            // updatePlaybackPaused() no-ops when the state hasn't changed.
            updatePlaybackPaused(world, pos, false);
        }
    }

    public static void cleanupPlaybackViewers(MinecraftServer server) {
        for (var it = PLAYBACK_VIEWERS.entrySet().iterator(); it.hasNext(); ) {
            var entry = it.next();
            PlaybackKey key = entry.getKey();
            Set<UUID> viewers = entry.getValue();
            for (var uuidIt = viewers.iterator(); uuidIt.hasNext(); ) {
                UUID uuid = uuidIt.next();
                ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
                if (player == null || player.getWorld().getRegistryKey() != key.world()) {
                    uuidIt.remove();
                }
            }
            if (viewers.isEmpty()) {
                it.remove();
                ServerWorld world = server.getWorld(key.world());
                if (world != null) {
                    updatePlaybackPaused(world, key.pos(), true);
                }
            }
        }
    }

    private static void updatePlaybackPaused(ServerWorld world, BlockPos pos, boolean paused) {
        if (world.getBlockEntity(pos) instanceof DisplayBlockEntity blockEntity) {
            if (blockEntity.isPlaybackPaused() != paused) {
                blockEntity.setPlaybackPaused(paused);
                blockEntity.markDirty();
                // Explicitly send the block entity NBT to tracking clients so
                // they see the updated playbackPaused value immediately.  The
                // plain markDirty()+updateListeners() path only marks the chunk
                // dirty; the block entity update is deferred until the next full
                // chunk sync, which can leave the client stuck reading a stale
                // playbackPaused=true and refusing to play.
                var packet = blockEntity.toUpdatePacket();
                if (packet != null) {
                    for (var player : net.fabricmc.fabric.api.networking.v1.PlayerLookup.tracking(world, pos)) {
                        player.networkHandler.sendPacket(packet);
                    }
                }
            }
        }
    }

    /**
     * Client-side only, decide whether a playback state packet should be sent.
     * The packet is sent when the in-range state changes, and additionally as a
     * periodic self-heal resync while the player is in range but the display is
     * still paused (see {@link #handlePlaybackState}).
     */
    public static boolean shouldSendPlaybackRangeUpdate(RegistryKey<World> world, BlockPos pos, boolean inRange, boolean displayPaused) {
        PlaybackKey key = new PlaybackKey(world, pos);
        Boolean previous = CLIENT_PLAYBACK_RANGE.get(key);
        Long sentAt = CLIENT_PLAYBACK_SENT_AT.get(key);
        long now = System.nanoTime();
        if (previous == null || previous != inRange) {
            CLIENT_PLAYBACK_RANGE.put(key, inRange);
            CLIENT_PLAYBACK_SENT_AT.put(key, now);
            return true;
        }
        // Self-heal: re-register presence while the display is stuck paused so
        // the server can reconcile it. Rate-limited to avoid packet spam.
        if (inRange && displayPaused && (sentAt == null || now - sentAt >= 2_000_000_000L)) {
            CLIENT_PLAYBACK_SENT_AT.put(key, now);
            return true;
        }
        return false;
    }

    // -----------------------------------------------------------------------
    // Protocol handshake (backward-compatible)
    // -----------------------------------------------------------------------

    /**
     * Client-side only, send a version handshake to the server.
     * The server responds with its own version. If both versions are
     * compatible, both sides switch to protobuf. Otherwise, both sides
     * continue using NBT packets.
     *
     * <p>Called once when the client first connects. Old servers that don't
     * register a handler for this channel simply ignore the packet.</p>
     */
    @Environment(EnvType.CLIENT)
    public static void sendHandshake() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeInt(ProtocolVersion.CURRENT_VERSION);
        buf.writeString(ProtocolVersion.MOD_VERSION);
        buf.writeString(ProtocolVersion.MC_VERSION);
        buf.writeBoolean(NativeLibrary.isAvailable());
        ClientPlayNetworking.send(HANDSHAKE_PACKET_ID, buf);
    }

    /**
     * Server-side handler for the version handshake.
     * If the client supports protobuf, the server marks the player as PROTO
     * and responds with its own version. Otherwise, the player stays LEGACY.
     */
    private static class HandshakeHandler implements ServerPlayNetworking.PlayChannelHandler {
        @Override
        public void receive(MinecraftServer server, ServerPlayerEntity player,
                           ServerPlayNetworkHandler handler, PacketByteBuf buf,
                           PacketSender responseSender) {
            int clientVersion = buf.readInt();
            String clientModVersion = buf.readString();
            String clientMcVersion = buf.readString();
            boolean clientHasNative = buf.readBoolean();

            WebStreamerMod.LOGGER.info("[Protocol] Handshake from {}: version={}, mod={}, mc={}, native={}",
                    player.getName().getString(), clientVersion, clientModVersion, clientMcVersion, clientHasNative);

            if (ProtocolVersion.isCompatible(clientVersion)) {
                PROTOCOL_STATES.put(player.getUuid(), ProtocolState.PROTO);
                // Respond with server version
                PacketByteBuf response = PacketByteBufs.create();
                response.writeInt(ProtocolVersion.CURRENT_VERSION);
                response.writeString(ProtocolVersion.MOD_VERSION);
                response.writeString(ProtocolVersion.MC_VERSION);
                response.writeBoolean(true); // server supports persistence
                response.writeBoolean(true); // server supports sync
                response.writeBoolean(false); // requires_op_for_config (dynamic)
                response.writeInt(50);       // max_displays_per_player
                response.writeInt(512);      // max_render_distance
                response.writeBoolean(true); // can_configure_displays
                response.writeBoolean(true); // can_use_server_sources
                responseSender.sendPacket(HANDSHAKE_PACKET_ID, response);

                WebStreamerMod.LOGGER.info("[Protocol] Player {} negotiated protobuf protocol", player.getName().getString());
            } else {
                PROTOCOL_STATES.put(player.getUuid(), ProtocolState.LEGACY);
                WebStreamerMod.LOGGER.info("[Protocol] Player {} using legacy NBT protocol (version {})",
                        player.getName().getString(), clientVersion);
            }
        }
    }

    /**
     * Client-side handler for the server's handshake response.
     * If the server supports protobuf, the client switches to the new protocol.
     */
    @Environment(EnvType.CLIENT)
    public static void registerHandshakeReceiver() {
        ClientPlayNetworking.registerGlobalReceiver(HANDSHAKE_PACKET_ID, (client, handler, buf, responseSender) -> {
            int serverVersion = buf.readInt();
            String serverModVersion = buf.readString();
            String serverMcVersion = buf.readString();
            boolean serverPersistence = buf.readBoolean();
            boolean serverSync = buf.readBoolean();
            boolean serverRequiresOp = buf.readBoolean();
            int maxDisplays = buf.readInt();
            int maxRenderDist = buf.readInt();
            boolean canConfigure = buf.readBoolean();
            boolean canUseSources = buf.readBoolean();

            client.executeSync(() -> {
                if (ProtocolVersion.isCompatible(serverVersion)) {
                    serverSupportsProtobuf = true;
                    WebStreamerMod.LOGGER.info("[Protocol] Server supports protobuf (v{}, mod {})",
                            serverVersion, serverModVersion);
                } else {
                    serverSupportsProtobuf = false;
                    WebStreamerMod.LOGGER.info("[Protocol] Server is legacy (v{}), using NBT packets", serverVersion);
                }
            });
        });
    }

    /**
     * Clean up protocol state when a player disconnects.
     */
    public static void cleanupPlayerState(MinecraftServer server) {
        for (var player : server.getPlayerManager().getPlayerList()) {
            // Keep state for connected players
        }
        // Remove state for disconnected players
        PROTOCOL_STATES.entrySet().removeIf(entry -> {
            return server.getPlayerManager().getPlayer(entry.getKey()) == null;
        });
    }

    private static record PlaybackKey(RegistryKey<World> world, BlockPos pos) { }
	
}