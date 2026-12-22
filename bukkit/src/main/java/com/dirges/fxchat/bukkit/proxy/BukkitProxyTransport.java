package com.dirges.fxchat.bukkit.proxy;

import com.dirges.fxchat.bukkit.FXChatBukkit;
import com.dirges.fxchat.common.protocol.ChatPacket;
import com.dirges.fxchat.common.protocol.MentionPacket;
import com.dirges.fxchat.common.protocol.PacketCodec;
import com.dirges.fxchat.common.protocol.PrivateMessagePacket;
import com.dirges.fxchat.common.protocol.MutePacket;
import com.dirges.fxchat.common.protocol.SystemMessagePacket;
import org.bukkit.entity.Player;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.jspecify.annotations.NonNull;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.logging.Level;

public final class BukkitProxyTransport implements PluginMessageListener, AutoCloseable {
    public static final String CHANNEL = "fxchat:main";

    private final FXChatBukkit plugin;
    private final BiConsumer<Player, Object> receiver;
    private final AtomicLong mentionRevision = new AtomicLong(System.nanoTime());
    private volatile boolean enabled;

    public BukkitProxyTransport(
            FXChatBukkit plugin,
            BiConsumer<Player, Object> receiver
    ) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.receiver = Objects.requireNonNull(receiver, "receiver");
    }

    public void enable() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, CHANNEL, this);
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, MentionPacket.CHANNEL);
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, MentionPacket.CHANNEL, this);
        enabled = true;
    }

    public void send(Player carrier, ChatPacket packet) {
        if (enabled) {
            carrier.sendPluginMessage(plugin, CHANNEL, PacketCodec.encode(packet));
        }
    }

    public void send(Player carrier, PrivateMessagePacket packet) {
        if (enabled) {
            carrier.sendPluginMessage(plugin, CHANNEL, PacketCodec.encode(packet));
        }
    }

    public void send(Player carrier, MutePacket packet) {
        if (enabled) {
            carrier.sendPluginMessage(plugin, CHANNEL, PacketCodec.encode(packet));
        }
    }

    public void send(Player carrier, SystemMessagePacket packet) {
        if (enabled) carrier.sendPluginMessage(plugin, CHANNEL, PacketCodec.encode(packet));
    }

    public void sendMentionStatus(Player player, boolean mentionable) {
        if (enabled) {
            long revision = mentionRevision.updateAndGet(previous -> Math.max(previous + 1, System.nanoTime()));
            player.sendPluginMessage(plugin, MentionPacket.CHANNEL, new MentionPacket.Status(revision, mentionable).encode());
        }
    }

    @Override
    public void onPluginMessageReceived(@NonNull String channel, @NonNull Player carrier, byte @NonNull [] data) {
        if (!enabled) {
            return;
        }
        try {
            if (MentionPacket.CHANNEL.equals(channel)) {
                if (MentionPacket.decode(data) == MentionPacket.Request.INSTANCE) {
                    receiver.accept(carrier, MentionPacket.Request.INSTANCE);
                }
                return;
            }
            if (CHANNEL.equals(channel)) {
                receiver.accept(carrier, PacketCodec.decodePacket(data));
            }
        } catch (IOException | RuntimeException exception) {
            plugin.getLogger().log(Level.WARNING, "Dropped malformed FXChat proxy packet", exception);
        }
    }

    @Override
    public void close() {
        enabled = false;
        plugin.getServer().getMessenger().unregisterOutgoingPluginChannel(plugin, CHANNEL);
        plugin.getServer().getMessenger().unregisterIncomingPluginChannel(plugin, CHANNEL, this);
        plugin.getServer().getMessenger().unregisterOutgoingPluginChannel(plugin, MentionPacket.CHANNEL);
        plugin.getServer().getMessenger().unregisterIncomingPluginChannel(plugin, MentionPacket.CHANNEL, this);
    }
}
