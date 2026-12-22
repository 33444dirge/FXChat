package com.dirges.fxchat.bukkit.chat;

import com.dirges.fxchat.bukkit.FXChatBukkit;
import com.dirges.fxchat.bukkit.api.event.FXChatSendEvent;
import com.dirges.fxchat.bukkit.config.MessageService;
import com.dirges.fxchat.bukkit.config.Settings;
import com.dirges.fxchat.bukkit.function.ChatFunctionService;
import com.dirges.fxchat.bukkit.hook.CustomNameplatesHook;
import com.dirges.fxchat.bukkit.moderation.MuteRecord;
import com.dirges.fxchat.bukkit.moderation.MuteService;
import com.dirges.fxchat.bukkit.moderation.GlobalMuteRecord;
import com.dirges.fxchat.bukkit.moderation.PrivateSpyService;
import com.dirges.fxchat.bukkit.moderation.IgnoreService;
import com.dirges.fxchat.bukkit.player.PlayerSessionManager;
import com.dirges.fxchat.bukkit.player.PlayerChannelService;
import com.dirges.fxchat.bukkit.player.PlayerSnapshot;
import com.dirges.fxchat.bukkit.protocol.SeenMessages;
import com.dirges.fxchat.bukkit.proxy.BukkitProxyTransport;
import com.dirges.fxchat.bukkit.render.MessageRenderer;
import com.dirges.fxchat.bukkit.scheduler.SchedulerFacade;
import com.dirges.fxchat.bukkit.script.ChatScriptService;
import com.dirges.fxchat.common.protocol.ChatPacket;
import com.dirges.fxchat.common.protocol.PrivateMessagePacket;
import com.dirges.fxchat.common.protocol.SystemMessagePacket;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class ChatService implements AutoCloseable, com.dirges.fxchat.bukkit.api.FXChatApi {
    private final FXChatBukkit plugin;
    private final SchedulerFacade scheduler;
    private final MessageService messages;
    private final PlayerSessionManager sessions;
    private final MessageRenderer renderer;
    private final ChatFunctionService functions;
    private final ChatScriptService scripts;
    private final BukkitProxyTransport transport;
    private final CustomNameplatesHook customNameplates;
    private final MuteService muteService;
    private final IgnoreService ignoreService;
    private final PlayerChannelService playerChannels;
    private final ChatFilterService filters;
    private Consumer<Player> leaveExternalChat;
    private final SeenMessages seenMessages = new SeenMessages();
    private final ConcurrentHashMap<UUID, Long> cooldowns = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, LastMessage> lastMessages = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ReplyTarget> replyTargets = new ConcurrentHashMap<>();
    private final PrivateSpyService privateSpies;
    private final AtomicBoolean closed = new AtomicBoolean();

    private volatile Settings settings;
    private volatile Settings baseSettings;
    private record RegisteredChannel(org.bukkit.plugin.Plugin owner,
            com.dirges.fxchat.bukkit.api.CustomChannel channel) {}
    private final Map<String, RegisteredChannel> customChannels = new ConcurrentHashMap<>();

    public Settings settings() { return settings; }

    @Override public synchronized Registration registerChannel(org.bukkit.plugin.Plugin owner,
            com.dirges.fxchat.bukkit.api.CustomChannel channel) {
        java.util.Objects.requireNonNull(owner);
        if (closed.get() || !owner.isEnabled()) throw new IllegalStateException("Plugin is disabled");
        String key = channel.id().toLowerCase(Locale.ROOT);
        var labels = new java.util.ArrayList<>(channel.commands());
        labels.add(channel.id());
        for (String label : labels) {
            if (settings.resolveChannel(label) != null)
                throw new IllegalArgumentException("Channel id/command already registered: " + label);
        }
        plugin.validateChannelCommands(channel.commands());
        RegisteredChannel entry = new RegisteredChannel(owner, channel);
        customChannels.put(key, entry);
        rebuildChannels();
        return () -> {
            synchronized (ChatService.this) {
                if (customChannels.remove(key, entry)) rebuildChannels();
            }
        };
    }

    public synchronized void unregisterChannels(org.bukkit.plugin.Plugin owner) {
        if (customChannels.entrySet().removeIf(e -> e.getValue().owner() == owner)) rebuildChannels();
    }

    private void rebuildChannels() {
        Map<String, Settings.ChannelSettings> merged = new java.util.HashMap<>(baseSettings.channels());
        for (var entry : customChannels.entrySet()) {
            var channel = entry.getValue().channel();
            merged.put(entry.getKey(), new Settings.ChannelSettings(channel.id(), channel.permission(),
                    0, false, channel.commands(), channel.format(), "", "", java.util.List.of()));
        }
        settings = baseSettings.withChannels(merged);
        plugin.refreshChannelCommands();
    }

    private RegisteredChannel customChannel(String id) {
        return id == null ? null : customChannels.get(id.toLowerCase(Locale.ROOT));
    }

    private String group(RegisteredChannel entry, UUID player) {
        if (entry == null || !entry.owner().isEnabled()) return null;
        try { return entry.channel().groupResolver().apply(player); }
        catch (RuntimeException exception) {
            plugin.getLogger().warning("Custom channel resolver failed: " + entry.channel().id());
            return null;
        }
    }

    private boolean mayEnter(Player player, String id) {
        var channel = settings.channel(id);
        return channel != null && player.hasPermission("fxchat.chat")
                && (channel.permission().isBlank() || player.hasPermission(channel.permission()))
                && (customChannel(id) == null || group(customChannel(id), player.getUniqueId()) != null);
    }

    @Override public boolean enterChannel(Player player, String requested) {
        String id = settings.resolveChannel(requested);
        if (closed.get() || !player.isOnline() || !mayEnter(player, id)
                || id.equals(settings.privateChannel())) return false;
        if (id.equalsIgnoreCase(activeChannel(player))) return true;
        return selectChannel(player, id);
    }

    @Override public boolean leaveChannel(Player player) {
        return enterChannel(player, settings.defaultChannel());
    }


    public ChatService(
            FXChatBukkit plugin,
            SchedulerFacade scheduler,
            MessageService messages,
            Settings settings,
            PlayerSessionManager sessions,
            MessageRenderer renderer,
            ChatFunctionService functions,
            ChatScriptService scripts,
            BukkitProxyTransport transport,
            Consumer<Player> leaveExternalChat,
            CustomNameplatesHook customNameplates,
            MuteService muteService,
            PrivateSpyService privateSpies,
            IgnoreService ignoreService,
            PlayerChannelService playerChannels,
            ChatFilterService filters
    ) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        this.messages = messages;
        this.settings = settings;
        this.baseSettings = settings;
        this.sessions = sessions;
        this.renderer = renderer;
        this.functions = functions;
        this.scripts = scripts;
        this.transport = transport;
        this.customNameplates = customNameplates;
        this.muteService = muteService;
        this.privateSpies = privateSpies;
        this.ignoreService = ignoreService;
        this.playerChannels = playerChannels;
        this.filters = filters;
        this.leaveExternalChat = leaveExternalChat;
    }

    public synchronized void updateSettings(Settings settings) {
        for (var entry : customChannels.values()) {
            var labels = new java.util.ArrayList<>(entry.channel().commands());
            labels.add(entry.channel().id());
            for (String label : labels) {
                if (settings.resolveChannel(label) != null)
                    throw new IllegalArgumentException("Config conflicts with registered channel: " + label);
            }
        }
        this.baseSettings = settings;
        rebuildChannels();
    }

    public boolean togglePrivateSpy(UUID playerId) {
        return privateSpies.toggle(playerId);
    }

    public boolean setPrivateSpy(UUID playerId, boolean enabled) {
        return privateSpies.set(playerId, enabled);
    }

    public void sendPrivateMessage(Player sender, String targetName, String rawMessage) {
        if (targetName == null || targetName.isBlank()) {
            messages.send(sender, "private.player-not-found");
            return;
        }
        PlayerSessionManager.OnlinePlayer target = sessions.onlineNameIndex()
                .get(targetName.toLowerCase(Locale.ROOT));
        if (target == null) {
            messages.send(sender, "private.player-not-found");
            return;
        }
        sendPrivateMessage(sender, target, rawMessage);
    }

    public void enterPrivateChannel(Player sender, String targetName) {
        if (closed.get() || !sender.isOnline()) {
            return;
        }
        Settings current = settings;
        if (!sender.hasPermission("fxchat.chat")) {
            messages.send(sender, "chat.no-permission");
            return;
        }
        if (targetName == null || targetName.isBlank()) {
            messages.send(sender, "private.player-required");
            return;
        }
        PlayerSessionManager.OnlinePlayer target = sessions.onlineNameIndex()
                .get(targetName.toLowerCase(Locale.ROOT));
        if (target == null || (!sessions.isLocal(target.id()) && !current.proxyEnabled())) {
            messages.send(sender, "private.player-not-found");
            return;
        }
        if (target.id().equals(sender.getUniqueId())) {
            messages.send(sender, "private.self");
            return;
        }
        String previousChannel = sessions.activeChannel(
                sender.getUniqueId(), current.defaultChannel(), current.privateChannel());
        if (previousChannel.equalsIgnoreCase(current.privateChannel())) {
            if (selectChannel(sender, current.defaultChannel())) {
                messages.send(sender, "command.channel-selected", Map.of(
                        "channel", current.defaultChannel()));
            }
            return;
        }
        leaveExternalChat.accept(sender);
        sessions.selectPrivateTarget(sender.getUniqueId(), target);
        messages.send(sender, "private.channel-entered", Map.of("player", target.name()));
        if (!previousChannel.equals(current.privateChannel())) {
            scripts.triggerChannelSwitch(
                    sender, previousChannel, current.privateChannel(), current.serverName(), current.privateChannel());
        }
    }

    public boolean exitPrivateChannel(Player sender) {
        if (closed.get() || !sender.isOnline()) {
            return false;
        }
        Settings current = settings;
        String active = sessions.activeChannel(
                sender.getUniqueId(), current.defaultChannel(), current.privateChannel());
        if (!active.equalsIgnoreCase(current.privateChannel())) {
            return false;
        }
        if (selectChannel(sender, current.defaultChannel())) {
            messages.send(sender, "command.channel-selected", Map.of(
                    "channel", current.defaultChannel()));
            return true;
        }
        return false;
    }

    public void replyPrivateMessage(Player sender, String rawMessage) {
        ReplyTarget target = replyTargets.get(sender.getUniqueId());
        if (target == null) {
            messages.send(sender, "private.no-reply");
            return;
        }
        sendPrivateMessage(sender, new PlayerSessionManager.OnlinePlayer(target.id(), target.name()), rawMessage);
    }

    public void handleChat(Player player, String rawMessage) {
        handleChat(player, rawMessage, false);
    }

    public MuteService.PersonalMute personalMute(UUID senderId) {
        return muteService.personal(senderId);
    }

    public void reportPendingMuteCheck(Player player) {
        if (!closed.get() && player.isOnline()) messages.send(player, "chat.checking-status");
    }

    public void handleChat(Player player, String rawMessage, boolean shadowAtReceipt) {
        if (rawMessage != null) handleIncoming(player, prepareIncoming(rawMessage), shadowAtReceipt);
    }

    public record Incoming(String message, String prefixChannel, ChatFilterService.Check check) {
        public boolean selfOnly() { return check != null && check.selfOnly(); }
    }

    // AsyncChatEvent and entity delivery share the same stripped text and immutable decision.
    public Incoming prepareIncoming(String raw) {
        Settings current = settings;
        String prefix = current.globalPrefix();
        String channel = !prefix.isEmpty() && raw.startsWith(prefix)
                ? current.resolveChannel(current.prefixChannel()) : null;
        String message = channel == null ? raw : raw.substring(prefix.length()).stripLeading();
        return new Incoming(message, channel, message.length() > current.maxMessageLength() ? null : checkChat(message));
    }

    private ChatFilterService.Check checkChat(String message) {
        return filters.checkChat(message, sessions.onlineNameIndex().keySet(), functions.customFunctionPatterns());
    }

    public void handleSudo(
            Player executor,
            String targetName,
            String rawMessage,
            String requestedChannel,
            String privateTargetName
    ) {
        if (closed.get() || !executor.isOnline()) {
            return;
        }
        if (!executor.hasPermission("fxchat.sudo")) {
            messages.send(executor, "command.no-permission");
            return;
        }
        PlayerSessionManager.OnlinePlayer target = targetName == null ? null
                : sessions.onlineNameIndex().get(targetName.toLowerCase(Locale.ROOT));
        if (target == null || !sessions.isLocal(target.id())) {
            messages.send(executor, "command.sudo-target-not-found");
            return;
        }
        Settings current = settings;
        String channelId = requestedChannel == null
                ? activeChannel(executor)
                : current.resolveChannel(requestedChannel);
        if (channelId == null) {
            messages.send(executor, "chat.channel-not-found");
            return;
        }
        if (channelId.equals(current.privateChannel())) {
            if (privateTargetName == null || privateTargetName.isBlank()) {
                messages.send(executor, "command.sudo-private-target-required");
                return;
            }
            PlayerSessionManager.OnlinePlayer privateTarget = sessions.onlineNameIndex()
                    .get(privateTargetName.toLowerCase(Locale.ROOT));
            if (privateTarget == null || (!sessions.isLocal(privateTarget.id()) && !current.proxyEnabled())) {
                messages.send(executor, "private.player-not-found");
                return;
            }
            sessions.runAt(target.id(), scheduler, targetPlayer ->
                    sendPrivateMessage(targetPlayer, privateTarget.name(), rawMessage));
            return;
        }
        sessions.runAt(target.id(), scheduler, targetPlayer ->
                    handleIncoming(targetPlayer, new Incoming(rawMessage, channelId, null), false));
    }

    public boolean isCustomChannel(String id) { return customChannel(id) != null; }

    public String channelAlias(String alias) {
        if (alias == null || alias.isBlank()) {
            return null;
        }
        String id = settings.resolveChannel(alias.toLowerCase(Locale.ROOT));
        RegisteredChannel custom = customChannel(id);
        if (custom != null && custom.channel().commands().stream().noneMatch(alias::equalsIgnoreCase)) return null;
        return id;
    }

    public boolean selectChannel(Player player, String channel) {
        Settings current = settings;
        String previousChannel = current.resolveChannel(sessions.activeChannel(
                player.getUniqueId(), current.defaultChannel(), current.privateChannel()));
        if (previousChannel == null) {
            previousChannel = current.defaultChannel();
        }
        String selectedChannel = current.resolveChannel(channel);
        if (selectedChannel == null || !mayEnter(player, selectedChannel)) {
            return false;
        }
        if (previousChannel.equalsIgnoreCase(selectedChannel)) {
            if (previousChannel.equalsIgnoreCase(current.defaultChannel())) {
                return false;
            }
            selectedChannel = current.defaultChannel();
        }
        leaveExternalChat.accept(player);
        sessions.selectChannel(player.getUniqueId(), selectedChannel);
        playerChannels.save(player.getUniqueId(), selectedChannel);
        scripts.triggerChannelSwitch(
                player, previousChannel, selectedChannel, current.serverName(), current.privateChannel());
        return true;
    }

    public String activeChannel(Player player) {
        Settings current = settings;
        String selected = sessions.activeChannel(player.getUniqueId(), current.defaultChannel(), current.privateChannel());
        if (selected.equalsIgnoreCase(current.privateChannel()) || current.resolveChannel(selected) != null) {
            return selected;
        }
        sessions.selectChannel(player.getUniqueId(), current.defaultChannel());
        return current.defaultChannel();
    }

    public void handleChannelAlias(Player player, String channelId, String rawMessage) {
        if (closed.get() || !player.isOnline()) {
            return;
        }
        Settings current = settings;
        Settings.ChannelSettings channel = current.channel(channelId);
        if (channel == null) {
            return;
        }
        if (channel.id().equals(current.privateChannel())) {
            messages.send(player, "private.player-required");
            return;
        }
        if (!channel.permission().isBlank() && !player.hasPermission(channel.permission())) {
            messages.send(player, "chat.channel-no-permission");
            return;
        }
        if (!mayEnter(player, channel.id())) {
            messages.send(player, "chat.channel-no-permission");
            return;
        }
        if (rawMessage == null || rawMessage.isBlank()) {
            boolean selected = selectChannel(player, channel.id());
            messages.send(player, selected
                    ? "command.channel-selected" : "command.channel-already-selected",
                    Map.of("channel", activeChannel(player)));
            return;
        }
        handleIncoming(player, new Incoming(rawMessage, channel.id(), null), false);
    }

    public void handleIncoming(Player player, Incoming input, boolean shadowAtReceipt) {
        if (closed.get() || !player.isOnline() || input.message() == null) {
            return;
        }
        Settings current = settings;
        if (!player.hasPermission("fxchat.chat")) {
            messages.send(player, "chat.no-permission");
            return;
        }
        Delivery delivery = deliveryFor(player, current, shadowAtReceipt);
        if (delivery == Delivery.BLOCKED) {
            return;
        }
        String channelId = input.prefixChannel();
        if (channelId == null) {
            channelId = sessions.selectedChannel(player.getUniqueId(), current.defaultChannel());
            PlayerSessionManager.OnlinePlayer privateTarget = sessions.privateTarget(player.getUniqueId());
            if (privateTarget != null) {
                PlayerSessionManager.OnlinePlayer currentTarget = sessions.onlineNameIndex()
                        .get(privateTarget.name().toLowerCase(Locale.ROOT));
                if (currentTarget == null || !currentTarget.id().equals(privateTarget.id())) {
                    sessions.clearPrivateTarget(player.getUniqueId());
                    messages.send(player, "private.player-not-found");
                    return;
                }
                sendPrivateMessageChecked(player, currentTarget, input.message(), current, delivery, input.check());
                return;
            }
        }

        sendPublicMessageChecked(player, channelId, input.message(), current, delivery, input.check());
    }

    private void sendPublicMessageChecked(Player player, String channelId, String rawMessage,
                                          Settings current, Delivery delivery, ChatFilterService.Check checked) {
        long processingStarted = current.debug() ? System.nanoTime() : 0L;
        Settings.ChannelSettings channel = current.channel(channelId);
        if (channel == null) {
            messages.send(player, "chat.channel-not-found");
            return;
        }
        // A registration may have closed since this settings snapshot was read.
        if (customChannel(channel.id()) == null && baseSettings.channel(channel.id()) == null) {
            messages.send(player, "chat.channel-not-found");
            return;
        }
        if (!channel.permission().isBlank() && !player.hasPermission(channel.permission())) {
            messages.send(player, "chat.channel-no-permission");
            return;
        }
        if (!mayEnter(player, channel.id())) {
            messages.send(player, "chat.channel-no-permission");
            return;
        }
        if (rawMessage.isBlank()) {
            return;
        }
        if (rawMessage.length() > current.maxMessageLength()) {
            messages.send(player, "chat.message-too-long");
            return;
        }

        String message = rawMessage;
        ChatFilterService.Check check = checked != null ? checked : checkChat(message);
        // Only publish messages that can actually be delivered to other players.
        if (delivery == Delivery.NORMAL && !check.selfOnly()) {
            FXChatSendEvent event = new FXChatSendEvent(player, channel.id(), rawMessage);
            Bukkit.getPluginManager().callEvent(event);
            if (event.isCancelled()) {
                return;
            }
            channel = current.channel(current.resolveChannel(event.getChannel()));
            if (channel == null) {
                messages.send(player, "chat.channel-not-found");
                return;
            }
            if (!channel.permission().isBlank() && !player.hasPermission(channel.permission())) {
                messages.send(player, "chat.channel-no-permission");
                return;
            }
            message = event.getMessage();
        }
        RegisteredChannel custom = customChannel(channel.id());
        String senderGroup = custom == null ? null : group(custom, player.getUniqueId());
        if (custom == null && baseSettings.channel(channel.id()) == null) {
            messages.send(player, "chat.channel-not-found");
            return;
        }
        if (custom != null && senderGroup == null) {
            messages.send(player, "chat.channel-no-permission");
            return;
        }
        if (message == null || message.isBlank()) {
            return;
        }
        if (message.length() > current.maxMessageLength()) {
            messages.send(player, "chat.message-too-long");
            return;
        }
        if (!message.equals(rawMessage)) check = checkChat(message);
        if (check.selfOnly()) {
            player.sendMessage(renderer.renderLiteral(player, current, channel, message));
            logFiltered(player, channel.id(), check.filtered());
            return;
        }
        leaveExternalChat.accept(player);
        if (!tryAcquireCooldown(player.getUniqueId(), current.cooldownMillis())) {
            messages.send(player, "chat.slow-down");
            return;
        }

        message = check.filtered();
        if (!tryRecordMessage(player.getUniqueId(), message, current.antiRepeatWindowMillis(),
                current.antiRepeatSimilarity())) {
            messages.send(player, "chat.repeated-message");
            return;
        }
        MessageRenderer.RenderedMessage rendered = renderer.render(player, current, channel, message, false);
        Component component = rendered.component();
        if (delivery == Delivery.SELF_ONLY) {
            player.sendMessage(component);
            logShadow(player, channel.id(), message);
            scripts.trigger(player, message, channel.id(), current.serverName(), true);
            return;
        }
        PlayerSnapshot snapshot = snapshot(player);
        UUID messageId = UUID.randomUUID();
        long preparedNanos = current.debug() ? System.nanoTime() - processingStarted : 0L;
        String deliveredChannelId = channel.id();
        double deliveredChannelRange = channel.range();
        seenMessages.markIfNew(messageId);
        sessions.broadcast(scheduler, component, channel, snapshot,
                (recipient, ignoredOrigin) -> !ignoreService.ignores(recipient.getUniqueId(), snapshot.id())
                        && (custom == null || (customChannel(deliveredChannelId) == custom
                        && senderGroup.equals(group(custom, snapshot.id()))
                        && senderGroup.equals(group(custom, recipient.getUniqueId())))),
                recipient -> {
                    if (current.debug() && recipient.getUniqueId().equals(snapshot.id())) {
                        plugin.getLogger().info("ChatDebug local-send message=" + messageId
                                + ", sender=" + snapshot.id() + ", preparation=" + preparedNanos / 1_000_000L
                                + "ms, delivery-wait=" + (System.nanoTime() - processingStarted - preparedNanos)
                                / 1_000_000L + "ms, at=" + System.currentTimeMillis());
                    }
                    functions.notifyMention(recipient, snapshot.id(), snapshot.name(),
                            rendered.mentionedPlayers(), rendered.mentionAll());
                },
                delivered -> {
                    if (current.debug()) {
                        plugin.getLogger().info("ChatDebug local-broadcast message=" + messageId
                                + ", recipients=" + delivered + ", elapsed="
                                + (System.nanoTime() - processingStarted) / 1_000_000L + "ms");
                    }
                    if (deliveredChannelRange > 0 && delivered <= 1) {
                        scheduler.runAtEntity(player, () -> {
                            if (player.isOnline()) {
                                messages.sendActionBar(player, "chat.no-one-heard",
                                        Map.of("channel", deliveredChannelId));
                            }
                        });
                    }
                });
        if (customNameplates != null && custom == null) {
            customNameplates.onPublicChat(
                    player,
                    renderer.prepareInput(player, message, MessageRenderer.ColorTarget.CHAT),
                    channel.id(),
                    renderer.hasMiniMessagePermission(player, MessageRenderer.ColorTarget.CHAT),
                    renderer.hasColorPermission(player, MessageRenderer.ColorTarget.CHAT, "legacy"));
        }
        if (current.proxyEnabled() && channel.crossServer()) {
            ChatPacket packet = new ChatPacket(
                    messageId,
                    System.currentTimeMillis(),
                    current.serverName(),
                    channel.id(),
                    snapshot.id(),
                    snapshot.name(),
                    GsonComponentSerializer.gson().serialize(component),
                    java.util.List.copyOf(rendered.mentionedPlayers()),
                    rendered.mentionAll(),
                    rendered.showcases()
            );
            transport.send(player, packet);
        }
        scripts.trigger(player, message, channel.id(), current.serverName(), false);
    }

    public void receiveRemote(ChatPacket packet) {
        if (closed.get() || !seenMessages.markIfNew(packet.messageId())) {
            return;
        }
        Settings current = settings;
        if (current.serverName().equalsIgnoreCase(packet.originServer())) {
            return;
        }
        Settings.ChannelSettings channel = current.channel(packet.channel());
        if (channel == null || !channel.crossServer()) {
            return;
        }
        functions.importShowcases(packet.showcases());
        Set<UUID> mentionedPlayers = Set.copyOf(packet.mentionedPlayers());
        try {
            Component component = GsonComponentSerializer.gson().deserialize(packet.componentJson());
            sessions.broadcast(scheduler, component, channel, null,
                    (recipient, ignoredOrigin) -> !ignoreService.ignores(recipient.getUniqueId(), packet.senderId()),
                    recipient -> functions.notifyMention(
                    recipient,
                    packet.senderId(),
                    packet.senderName(),
                    mentionedPlayers,
                    packet.mentionAll()),
                    ignored -> { });
        } catch (RuntimeException exception) {
            plugin.getLogger().warning("Dropped FXChat message with invalid component data");
        }
    }

    public void sendSystemMessage(SystemMessagePacket packet) {
        if (packet.targetId() != null) {
            sessions.runAt(packet.targetId(), scheduler,
                    player -> player.sendMessage(messages.componentText(packet.message())));
            return;
        }
        for (UUID playerId : sessions.onlineIds()) {
            sessions.runAt(playerId, scheduler,
                    player -> player.sendMessage(messages.componentText(packet.message())));
        }
    }

    public void receiveSystemMessage(SystemMessagePacket packet) {
        if (packet.originServer().equalsIgnoreCase(settings.serverName())) {
            return;
        }
        sendSystemMessage(packet);
    }

    public void receivePrivateRemote(PrivateMessagePacket packet) {
        Settings current = settings;
        boolean targetLocal = sessions.isLocal(packet.targetId());
        if (closed.get() || !seenMessages.markIfNew(packet.messageId())) {
            return;
        }
        functions.importShowcases(packet.showcases());
        try {
            Component receiverComponent = GsonComponentSerializer.gson().deserialize(packet.receiverComponentJson());
            Component spyComponent = GsonComponentSerializer.gson().deserialize(packet.componentJson());
            String senderName = packet.senderName();
            if (targetLocal) {
                sessions.runAt(packet.targetId(), scheduler, target -> {
                    if (ignoreService.ignores(target.getUniqueId(), packet.senderId())) {
                        return;
                    }
                    target.sendMessage(receiverComponent);
                    replyTargets.put(packet.targetId(), new ReplyTarget(packet.senderId(), senderName));
                    scripts.triggerPrivateReceived(
                            target, packet.senderName(), packet.message(), packet.originServer(),
                            current.privateChannel());
                });
            }
            if (!privateSpies.isEmpty()) {
                sendPrivateSpyMessage(packet.senderId(), packet.targetId(), spyComponent);
            }
        } catch (RuntimeException exception) {
            plugin.getLogger().warning("Dropped FXChat private message with invalid component data");
        }
    }

    public void removePlayer(UUID playerId) {
        muteService.quit(playerId);
        cooldowns.remove(playerId);
        lastMessages.remove(playerId);
        functions.removePlayer(playerId);
        replyTargets.remove(playerId);
        replyTargets.entrySet().removeIf(entry -> entry.getValue().id().equals(playerId));
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            customChannels.clear();
            cooldowns.clear();
            lastMessages.clear();
            replyTargets.clear();
            seenMessages.clear();
            leaveExternalChat = player -> { };
        }
    }

    private void sendPrivateMessage(
            Player sender,
            PlayerSessionManager.OnlinePlayer target,
            String rawMessage
    ) {
        if (closed.get() || !sender.isOnline()) {
            return;
        }
        if (!sender.hasPermission("fxchat.chat")) {
            messages.send(sender, "chat.no-permission");
            return;
        }
        Settings current = settings;
        Delivery delivery = deliveryFor(sender, current, false);
        if (delivery != Delivery.BLOCKED) {
            sendPrivateMessageChecked(sender, target, rawMessage, current, delivery, null);
        }
    }

    private void sendPrivateMessageChecked(Player sender, PlayerSessionManager.OnlinePlayer target,
                                           String rawMessage, Settings current, Delivery delivery, ChatFilterService.Check checked) {
        if (target.id().equals(sender.getUniqueId())) {
            messages.send(sender, "private.self");
            return;
        }
        if (delivery == Delivery.NORMAL && ignoreService.ignores(target.id(), sender.getUniqueId())) {
            messages.send(sender, "private.player-ignored");
            return;
        }
        if (!sessions.isLocal(target.id()) && !current.proxyEnabled()) {
            messages.send(sender, "private.player-not-found");
            return;
        }
        if (rawMessage == null || rawMessage.isBlank()) {
            messages.send(sender, "private.usage");
            return;
        }
        if (rawMessage.length() > current.maxMessageLength()) {
            messages.send(sender, "chat.message-too-long");
            return;
        }
        ChatFilterService.Check check = checked != null ? checked : checkChat(rawMessage);
        if (check.selfOnly()) {
            sender.sendMessage(renderer.renderPrivateLiteral(sender, current, target.name(), rawMessage));
            logFiltered(sender, current.privateChannel() + " -> " + target.name(), check.filtered());
            return;
        }
        leaveExternalChat.accept(sender);
        String message = check.filtered();
        if (message.isBlank()) {
            return;
        }
        if (!tryRecordMessage(sender.getUniqueId(), message, current.antiRepeatWindowMillis(),
                current.antiRepeatSimilarity())) {
            messages.send(sender, "chat.repeated-message");
            return;
        }

        MessageRenderer.PrivateRenderedMessage rendered = renderer.renderPrivate(
                sender,
                current,
                message,
                current.privateSenderFormat(),
                current.privateReceiverFormat(),
                current.privateSpyFormat(),
                target.name(),
                false
        );
        Component senderComponent = rendered.senderComponent();
        replyTargets.put(sender.getUniqueId(), new ReplyTarget(target.id(), target.name()));
        if (delivery == Delivery.SELF_ONLY) {
            sender.sendMessage(senderComponent);
            logShadow(sender, current.privateChannel() + " -> " + target.name(), message);
            scripts.triggerPrivateSent(sender, target.name(), message, current.serverName(), current.privateChannel(), true);
            return;
        }
        Component receiverComponent = rendered.receiverComponent();
        Component spyComponent = rendered.spyComponent();
        UUID messageId = UUID.randomUUID();
        seenMessages.markIfNew(messageId);
        String senderName = sender.getName();
        sessions.runAt(target.id(), scheduler, targetPlayer -> {
            targetPlayer.sendMessage(receiverComponent);
            functions.notifyMention(
                    targetPlayer,
                    sender.getUniqueId(),
                    sender.getName(),
                    rendered.mentionedPlayers(),
                    rendered.mentionAll());
            replyTargets.put(target.id(), new ReplyTarget(sender.getUniqueId(), senderName));
            scripts.triggerPrivateReceived(
                    targetPlayer, senderName, message, current.serverName(), current.privateChannel());
        });
        sender.sendMessage(senderComponent);
        sendPrivateSpyMessage(
                sender.getUniqueId(),
                target.id(),
                spyComponent
        );
        if (current.proxyEnabled()) {
            transport.send(sender, new PrivateMessagePacket(
                    messageId,
                    System.currentTimeMillis(),
                    current.serverName(),
                    sender.getUniqueId(),
                    senderName,
                    target.id(),
                    target.name(),
                    message,
                    GsonComponentSerializer.gson().serialize(spyComponent),
                    GsonComponentSerializer.gson().serialize(receiverComponent),
                    rendered.showcases()
            ));
        }
        scripts.triggerPrivateSent(
                sender, target.name(), message, current.serverName(), current.privateChannel(), false);
    }

    private void sendPrivateSpyMessage(
            UUID senderId,
            UUID targetId,
            Component component
    ) {
        if (privateSpies.isEmpty()) {
            return;
        }
        for (UUID spyId : privateSpies.enabled()) {
            if (spyId.equals(senderId) || spyId.equals(targetId)) {
                continue;
            }
            sessions.runAt(spyId, scheduler, spy -> {
                if (spy.isOnline()) {
                    spy.sendMessage(component);
                }
            });
        }
    }

    private PlayerSnapshot snapshot(Player player) {
        Location location = player.getLocation();
        return new PlayerSnapshot(
                player.getUniqueId(),
                player.getName(),
                location.getWorld().getUID(),
                location.getX(),
                location.getY(),
                location.getZ()
        );
    }

    private boolean tryAcquireCooldown(UUID playerId, long cooldownMillis) {
        if (cooldownMillis <= 0) {
            return true;
        }
        long now = System.currentTimeMillis();
        boolean[] accepted = {false};
        cooldowns.compute(playerId, (ignored, last) -> {
            if (last == null || now - last >= cooldownMillis) {
                accepted[0] = true;
                return now;
            }
            return last;
        });
        return accepted[0];
    }

    private boolean tryRecordMessage(UUID playerId, String message, long windowMillis, double similarityThreshold) {
        long now = System.currentTimeMillis();
        String normalized = normalizeMessage(message);
        boolean[] accepted = {false};
        lastMessages.compute(playerId, (ignored, previous) -> {
            if (windowMillis > 0 && previous != null && now - previous.sentAt() < windowMillis
                    && similarityThreshold > 0D && similarity(previous.message(), normalized) >= similarityThreshold) {
                return previous;
            }
            accepted[0] = true;
            return new LastMessage(normalized, now);
        });
        return accepted[0];
    }

    private static String normalizeMessage(String message) {
        return message.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static double similarity(String first, String second) {
        String normalizedFirst = removeSigns(first);
        String normalizedSecond = removeSigns(second);
        int longest = Math.max(normalizedFirst.length(), normalizedSecond.length());
        if (longest == 0) {
            return 1D;
        }
        int[] previous = new int[normalizedSecond.length() + 1];
        int[] current = new int[normalizedSecond.length() + 1];
        for (int row = 1; row <= normalizedFirst.length(); row++) {
            current[0] = 0;
            for (int column = 1; column <= normalizedSecond.length(); column++) {
                if (normalizedFirst.charAt(row - 1) == normalizedSecond.charAt(column - 1)) {
                    current[column] = previous[column - 1] + 1;
                } else {
                    current[column] = Math.max(previous[column], current[column - 1]);
                }
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return (double) previous[normalizedSecond.length()] / longest;
    }

    private static String removeSigns(String message) {
        StringBuilder result = new StringBuilder(message.length());
        for (int index = 0; index < message.length(); index++) {
            char character = message.charAt(index);
            if ((character >= 0x4E00 && character <= 0X9FA5)
                    || (character >= 'a' && character <= 'z')
                    || (character >= 'A' && character <= 'Z')
                    || (character >= '0' && character <= '9')) {
                result.append(character);
            }
        }
        return result.toString();
    }

    private enum Delivery { NORMAL, SELF_ONLY, BLOCKED }

    private void logFiltered(Player sender, String destination, String masked) {
        plugin.getLogger().info("[WordFilter] " + sender.getName() + " [" + destination + "] "
                + masked.replace('\r', ' ').replace('\n', ' '));
    }

    private void logShadow(Player sender, String destination, String filteredMessage) {
        plugin.getLogger().info("[ShadowMute] " + sender.getName() + " [" + destination + "] "
                + filteredMessage.replace('\r', ' ').replace('\n', ' '));
    }

    private Delivery deliveryFor(Player player, Settings current, boolean shadowAtReceipt) {
        GlobalMuteRecord global = muteService.global();
        if (global != null) {
            messages.send(player, "muteall.muted", Map.of(
                    "reason", global.reason(),
                    "remaining", MuteService.remaining(global.expiresAt(), System.currentTimeMillis())
            ));
            return Delivery.BLOCKED;
        }
        // Expiry between AsyncChatEvent and the entity task must not publish a suppressed message.
        if (shadowAtReceipt) {
            return Delivery.SELF_ONLY;
        }
        MuteService.PersonalMute personal = personalMute(player.getUniqueId());
        if (personal.pending()) {
            reportPendingMuteCheck(player);
            return Delivery.BLOCKED;
        }
        MuteRecord record = personal.record();
        if (record == null) {
            return Delivery.NORMAL;
        }
        if (current.shadowMute()) {
            return Delivery.SELF_ONLY;
        }
        messages.send(player, "mute.muted", Map.of(
                "reason", record.reason(),
                "remaining", MuteService.remaining(record, System.currentTimeMillis())
        ));
        return Delivery.BLOCKED;
    }

    private record ReplyTarget(UUID id, String name) {
    }

    private record LastMessage(String message, long sentAt) {
    }
}
