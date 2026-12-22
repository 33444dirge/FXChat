package com.dirges.fxchat.velocity;

import com.dirges.fxchat.common.protocol.ChatPacket;
import com.dirges.fxchat.common.protocol.DirectoryPacket;
import com.dirges.fxchat.common.protocol.MentionDirectoryPacket;
import com.dirges.fxchat.common.protocol.MentionPacket;
import com.dirges.fxchat.common.protocol.PacketCodec;
import com.dirges.fxchat.common.protocol.PrivateMessagePacket;
import com.dirges.fxchat.common.protocol.MutePacket;
import com.dirges.fxchat.common.protocol.SystemMessagePacket;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.scheduler.ScheduledTask;
import com.velocitypowered.api.plugin.Plugin;
import com.google.inject.Inject;
import org.slf4j.Logger;

import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@Plugin(
        id = "fxchat",
        name = "FXChat",
        version = "1.0.5-SNAPSHOT",
        authors = {"33444_dirge"}
)
public final class FXChatVelocity {
    private static final MinecraftChannelIdentifier CHANNEL = MinecraftChannelIdentifier.create("fxchat", "main");
    private static final MinecraftChannelIdentifier MENTIONS = MinecraftChannelIdentifier.from(MentionPacket.CHANNEL);
    private static final long MIN_FORWARD_INTERVAL_MILLIS = 100L;

    private final ProxyServer proxy;
    private final Logger logger;
    private final ConcurrentHashMap<UUID, Long> lastForward = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, String> playerNames = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, BackendMentionState> mentionStates = new ConcurrentHashMap<>();
    private final AtomicLong mentionRevision = new AtomicLong(System.nanoTime());
    private final Object directoryLock = new Object();
    private volatile ScheduledTask directoryTask;
    private volatile boolean enabled;

    @Inject
    public FXChatVelocity(ProxyServer proxy, Logger logger) {
        this.proxy = proxy;
        this.logger = logger;
    }

    @Subscribe
    public void onProxyInitialization(ProxyInitializeEvent event) {
        proxy.getChannelRegistrar().register(CHANNEL, MENTIONS);
        enabled = true;
        proxy.getAllPlayers().forEach(player -> {
            playerNames.put(player.getUniqueId(), player.getUsername());
            requestMentionStatus(player);
        });
        requestDirectoryBroadcast();
        logger.info("FXChat Velocity bridge enabled.");
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent event) {
        playerNames.put(event.getPlayer().getUniqueId(), event.getPlayer().getUsername());
        requestDirectoryBroadcast();
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        playerNames.remove(playerId);
        lastForward.remove(playerId);
        mentionStates.computeIfPresent(playerId, (id, state) ->
                state.connection().getPlayer() == event.getPlayer() ? null : state);
        requestDirectoryBroadcast();
    }

    @Subscribe
    public void onServerPostConnect(ServerPostConnectEvent event) {
        Player player = event.getPlayer();
        mentionStates.computeIfPresent(player.getUniqueId(), (id, state) ->
                isCurrent(state.connection()) ? state : null);
        requestMentionStatus(player);
        requestDirectoryBroadcast();
    }

    private void requestMentionStatus(Player player) {
        player.getCurrentServer().ifPresent(connection ->
                connection.sendPluginMessage(MENTIONS, MentionPacket.Request.INSTANCE.encode()));
    }

    @Subscribe
    public void onPluginMessage(PluginMessageEvent event) {
        if (!enabled) {
            return;
        }
        if (MENTIONS.equals(event.getIdentifier())) {
            event.setResult(PluginMessageEvent.ForwardResult.handled());
            if (event.getSource() instanceof ServerConnection connection) {
                receiveMentionStatus(connection, event.getData());
            }
            return;
        }
        if (!CHANNEL.equals(event.getIdentifier())) {
            return;
        }
        event.setResult(PluginMessageEvent.ForwardResult.handled());
        Player player;
        String origin;
        if (event.getSource() instanceof ServerConnection sourceServer) {
            player = sourceServer.getPlayer();
            origin = sourceServer.getServerInfo().getName();
        } else if (event.getSource() instanceof Player sourcePlayer) {
            Optional<ServerConnection> sourceServer = sourcePlayer.getCurrentServer();
            if (sourceServer.isEmpty()) {
                return;
            }
            player = sourcePlayer;
            origin = sourceServer.get().getServerInfo().getName();
        } else {
            return;
        }
        if (!tryAcquire(player.getUniqueId())) {
            return;
        }

        try {
            Object decoded = PacketCodec.decodePacket(event.getData());
            if (decoded instanceof ChatPacket received) {
                ChatPacket packet = new ChatPacket(
                        received.messageId(),
                        received.createdAt(),
                        origin,
                        received.channel(),
                        received.senderId(),
                        received.senderName(),
                        received.componentJson(),
                        received.mentionedPlayers(),
                        received.mentionAll(),
                        received.showcases()
                );
                forward(packet, origin);
            } else if (decoded instanceof PrivateMessagePacket received) {
                PrivateMessagePacket packet = new PrivateMessagePacket(
                        received.messageId(),
                        received.createdAt(),
                        origin,
                        received.senderId(),
                        received.senderName(),
                        received.targetId(),
                        received.targetName(),
                        received.message(),
                        received.componentJson(),
                        received.receiverComponentJson(),
                        received.showcases()
                );
                forward(packet, origin);
            } else if (decoded instanceof MutePacket received) {
                MutePacket packet = new MutePacket(
                        received.updateId(),
                        received.createdAt(),
                        origin,
                        received.playerId(),
                        received.playerName(),
                        received.reason(),
                        received.mutedBy(),
                        received.mutedAt(),
                        received.expiresAt()
                );
                forward(packet, origin);
            } else if (decoded instanceof SystemMessagePacket received) {
                SystemMessagePacket packet = new SystemMessagePacket(
                        received.messageId(), received.createdAt(), origin, received.targetId(), received.message());
                forward(packet, origin);
            }
        } catch (IOException | RuntimeException exception) {
            logger.warn("Dropped malformed FXChat backend packet", exception);
        }
    }

    private void receiveMentionStatus(ServerConnection connection, byte[] data) {
        try {
            if (!(MentionPacket.decode(data) instanceof MentionPacket.Status status)) {
                return;
            }
            UUID playerId = connection.getPlayer().getUniqueId();
            BackendMentionState updated = new BackendMentionState(connection, status);
            if (mentionStates.compute(playerId, (id, previous) -> {
                if (!isCurrent(connection) || previous != null && previous.connection() == connection
                        && previous.status().revision() >= status.revision()) {
                    return previous;
                }
                return updated;
            }) == updated) {
                requestDirectoryBroadcast();
            }
        } catch (IOException exception) {
            logger.warn("Dropped malformed FXChat mention status", exception);
        }
    }

    private boolean isCurrent(ServerConnection connection) {
        Player player = connection.getPlayer();
        return proxy.getPlayer(player.getUniqueId()).orElse(null) == player
                && player.getCurrentServer().orElse(null) == connection;
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        enabled = false;
        synchronized (directoryLock) {
            if (directoryTask != null) {
                directoryTask.cancel();
                directoryTask = null;
            }
        }
        proxy.getChannelRegistrar().unregister(CHANNEL, MENTIONS);
        lastForward.clear();
        playerNames.clear();
        mentionStates.clear();
    }

    private void forward(ChatPacket packet, String originServer) {
        byte[] data;
        try {
            data = PacketCodec.encode(packet);
        } catch (RuntimeException exception) {
            logger.warn("Could not encode FXChat packet for forwarding", exception);
            return;
        }

        Collection<RegisteredServer> servers = proxy.getAllServers();
        for (RegisteredServer server : servers) {
            if (server.getServerInfo().getName().equalsIgnoreCase(originServer)) {
                continue;
            }
            server.sendPluginMessage(CHANNEL, data);
        }
    }

    private void forward(PrivateMessagePacket packet, String originServer) {
        byte[] data;
        try {
            data = PacketCodec.encode(packet);
        } catch (RuntimeException exception) {
            logger.warn("Could not encode FXChat private packet for forwarding", exception);
            return;
        }

        for (RegisteredServer server : proxy.getAllServers()) {
            if (server.getServerInfo().getName().equalsIgnoreCase(originServer)) {
                continue;
            }
            server.sendPluginMessage(CHANNEL, data);
        }
    }

    private void forward(MutePacket packet, String originServer) {
        byte[] data;
        try {
            data = PacketCodec.encode(packet);
        } catch (RuntimeException exception) {
            logger.warn("Could not encode FXChat mute packet for forwarding", exception);
            return;
        }

        for (RegisteredServer server : proxy.getAllServers()) {
            if (server.getServerInfo().getName().equalsIgnoreCase(originServer)) {
                continue;
            }
            server.sendPluginMessage(CHANNEL, data);
        }
    }

    private void forward(SystemMessagePacket packet, String originServer) {
        byte[] data;
        try {
            data = PacketCodec.encode(packet);
        } catch (RuntimeException exception) {
            logger.warn("Could not encode FXChat system message for forwarding", exception);
            return;
        }
        for (RegisteredServer server : proxy.getAllServers()) {
            if (server.getServerInfo().getName().equalsIgnoreCase(originServer)) continue;
            server.sendPluginMessage(CHANNEL, data);
        }
    }

    private void broadcastDirectory() {
        if (!enabled) {
            return;
        }
        byte[] data;
        Map<UUID, String> names = Map.copyOf(playerNames);
        try {
            data = PacketCodec.encode(new DirectoryPacket(names));
        } catch (RuntimeException exception) {
            logger.warn("Could not encode FXChat player directory", exception);
            return;
        }
        long revision = mentionRevision.updateAndGet(previous -> Math.max(previous + 1, System.nanoTime()));
        Map<RegisteredServer, Set<UUID>> localMentionable = new HashMap<>();
        Set<UUID> mentionable = new HashSet<>();
        mentionStates.forEach((id, state) -> {
            if (isCurrent(state.connection())) {
                Set<UUID> local = localMentionable.computeIfAbsent(state.connection().getServer(),
                        ignored -> new HashSet<>());
                if (state.status().mentionable() && names.containsKey(id)) {
                    local.add(id);
                    mentionable.add(id);
                }
            }
        });
        for (RegisteredServer server : proxy.getAllServers()) {
            Set<UUID> local = localMentionable.get(server);
            if (local == null) {
                server.sendPluginMessage(CHANNEL, data);
                continue;
            }
            Set<UUID> remote = new HashSet<>(mentionable);
            // After a player leaves, its prior local state must not be reused as a remote confirmation.
            remote.removeAll(local);
            try {
                server.sendPluginMessage(CHANNEL, PacketCodec.encode(new MentionDirectoryPacket(revision, names, remote)));
            } catch (IllegalArgumentException exception) {
                logger.warn("Could not encode FXChat mention directory", exception);
                server.sendPluginMessage(CHANNEL, data);
            }
        }
    }

    private void requestDirectoryBroadcast() {
        if (!enabled) {
            return;
        }
        synchronized (directoryLock) {
            if (directoryTask != null) {
                return;
            }
            directoryTask = proxy.getScheduler().buildTask(this, () -> {
                synchronized (directoryLock) {
                    directoryTask = null;
                }
                broadcastDirectory();
            }).delay(100L, TimeUnit.MILLISECONDS).schedule();
        }
    }

    private boolean tryAcquire(UUID playerId) {
        long now = System.currentTimeMillis();
        boolean[] accepted = {false};
        lastForward.compute(playerId, (ignored, previous) -> {
            if (previous == null || now - previous >= MIN_FORWARD_INTERVAL_MILLIS) {
                accepted[0] = true;
                return now;
            }
            return previous;
        });
        if (lastForward.size() > 4096) {
            lastForward.entrySet().removeIf(entry -> now - entry.getValue() > 60_000L);
        }
        return accepted[0];
    }

    private record BackendMentionState(ServerConnection connection, MentionPacket.Status status) { }
}
