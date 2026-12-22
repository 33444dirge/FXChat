package com.dirges.fxchat.bukkit.listener;

import com.dirges.fxchat.bukkit.chat.ChatService;
import com.dirges.fxchat.bukkit.chat.ChatFilterService;
import com.dirges.fxchat.bukkit.chat.MentionCompletionService;
import com.dirges.fxchat.bukkit.function.ShowcaseStore;
import com.dirges.fxchat.bukkit.function.ChatFunctionService;
import com.dirges.fxchat.bukkit.hook.BlockLockerHook;
import com.dirges.fxchat.bukkit.moderation.IgnoreService;
import com.dirges.fxchat.bukkit.player.PlayerSessionManager;
import com.dirges.fxchat.bukkit.render.MessageRenderer;
import com.dirges.fxchat.bukkit.scheduler.SchedulerFacade;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.UUID;
import java.util.function.Consumer;

public final class FXChatListener implements Listener {
    private final SchedulerFacade scheduler;
    private final ChatService chatService;
    private final ChatFilterService filters;
    private final PlayerSessionManager sessions;
    private final MentionCompletionService mentionCompletions;
    private final ChatFunctionService functions;
    private final BlockLockerHook blockLocker;
    private final IgnoreService ignoreService;
    private final MessageRenderer renderer;
    private final Consumer<Player> initializeSession;

    public FXChatListener(
            SchedulerFacade scheduler,
            ChatService chatService,
            ChatFilterService filters,
            PlayerSessionManager sessions,
            MentionCompletionService mentionCompletions,
            ChatFunctionService functions,
            BlockLockerHook blockLocker,
            IgnoreService ignoreService,
            MessageRenderer renderer,
            Consumer<Player> initializeSession
    ) {
        this.scheduler = scheduler;
        this.chatService = chatService;
        this.filters = filters;
        this.sessions = sessions;
        this.mentionCompletions = mentionCompletions;
        this.functions = functions;
        this.blockLocker = blockLocker;
        this.ignoreService = ignoreService;
        this.renderer = renderer;
        this.initializeSession = initializeSession;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void traceChatStart(AsyncChatEvent event) {
        if (chatService.settings().debug()) {
            Bukkit.getLogger().info("[FXChat] ChatDebug event-start sender="
                    + event.getPlayer().getUniqueId() + ", at=" + System.currentTimeMillis());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        event.viewers().clear();
        Player player = event.getPlayer();
        UUID senderId = player.getUniqueId();
        var personal = chatService.personalMute(senderId);
        if (personal.pending()) {
            event.setCancelled(true);
            scheduler.executeAtEntity(player, () -> chatService.reportPendingMuteCheck(player));
            return;
        }
        // A bridge at MONITOR can forward uncancelled chat even with no viewers.
        boolean shadow = chatService.settings().shadowMute() && personal.record() != null;
        var input = chatService.prepareIncoming(PlainTextComponentSerializer.plainText().serialize(event.message()));
        if (shadow || input.selfOnly() || input.check() == null) {
            event.setCancelled(true);
        }
        if (!chatService.settings().debug()) {
            scheduler.executeAtEntity(player, () -> chatService.handleIncoming(player, input, shadow));
            return;
        }
        long received = System.nanoTime();
        Bukkit.getLogger().info("[FXChat] ChatDebug received sender=" + senderId
                + ", at=" + System.currentTimeMillis());
        scheduler.executeAtEntity(player, () -> {
            long started = System.nanoTime();
            chatService.handleIncoming(player, input, shadow);
            long finished = System.nanoTime();
            if (chatService.settings().debug()) {
                Bukkit.getLogger().info("[FXChat] ChatDebug handled sender=" + senderId
                        + ", scheduler-wait=" + (started - received) / 1_000_000L
                        + "ms, processing=" + (finished - started) / 1_000_000L + "ms");
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onChannelCommand(PlayerCommandPreprocessEvent event) {
        String input = event.getMessage();
        if (input.length() < 2 || input.charAt(0) != '/') {
            return;
        }
        String commandLine = input.substring(1).stripLeading();
        if (commandLine.isEmpty()) {
            return;
        }
        String[] parts = commandLine.split("\\s+", 2);
        String alias = parts[0];
        if (alias.indexOf(':') >= 0) {
            return;
        }
        String channelId = chatService.channelAlias(alias);
        if (channelId == null) {
            return;
        }
        String message = parts.length > 1 ? parts[1] : "";
        event.setCancelled(true);
        Player player = event.getPlayer();
        if (Bukkit.isOwnedByCurrentRegion(player)) {
            chatService.handleChannelAlias(player, channelId, message);
        } else {
            scheduler.runAtEntity(player, () -> chatService.handleChannelAlias(player, channelId, message));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        initializeSession.accept(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        sessions.quit(playerId);
        chatService.removePlayer(playerId);
        mentionCompletions.forget(playerId);
        mentionCompletions.refresh();
    }

    @EventHandler
    public void onShowcaseClick(InventoryClickEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof IgnoreService.Holder) {
            ignoreService.handleClick(event);
            return;
        }
        if (event.getView().getTopInventory().getHolder(false) instanceof ShowcaseStore.Holder) {
            event.setCancelled(true);
            if (event.getClickedInventory() == event.getView().getTopInventory()
                    && event.getWhoClicked() instanceof Player player) {
                functions.openShulkerPreview(player, event.getCurrentItem());
            }
        }
    }

    @EventHandler
    public void onShowcaseDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof IgnoreService.Holder) {
            event.setCancelled(true);
            return;
        }
        if (event.getView().getTopInventory().getHolder(false) instanceof ShowcaseStore.Holder) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onSignChange(SignChangeEvent event) {
        boolean blockLockerProtection = blockLocker != null && blockLocker.isProtectionSign(event);
        for (int line = 0; line < 4; line++) {
            String original = event.getLine(line);
            if (blockLockerProtection && (line == 0 || isBlockLockerAccessEntry(original))) {
                continue;
            }
            String filtered = filters.filterSign(original);
            if (!original.equals(filtered)) {
                event.line(line, renderer.renderInput(event.getPlayer(), filtered, MessageRenderer.ColorTarget.SIGN));
            } else if (renderer.hasAnyColorPermission(event.getPlayer(), MessageRenderer.ColorTarget.SIGN)) {
                event.line(line, renderer.renderInput(event.getPlayer(), original, MessageRenderer.ColorTarget.SIGN));
            }
        }
    }

    private static boolean isBlockLockerAccessEntry(String text) {
        return text != null && !text.isEmpty() && text.chars().allMatch(character ->
                (character >= 'a' && character <= 'z')
                        || (character >= 'A' && character <= 'Z')
                        || (character >= '0' && character <= '9')
                        || character == '_');
    }

    @EventHandler
    public void onPrepareAnvil(PrepareAnvilEvent event) {
        if (!(event.getView().getPlayer() instanceof Player player)) {
            return;
        }
        ItemStack result = event.getResult();
        if (result == null || result.getType().isAir()) {
            return;
        }
        ItemMeta meta = result.getItemMeta();
        boolean changed = false;
        boolean renderColors = renderer.hasAnyColorPermission(player, MessageRenderer.ColorTarget.ANVIL);
        if (meta.hasDisplayName()) {
            Component name = meta.displayName();
            String original = PlainTextComponentSerializer.plainText().serialize(name);
            String filtered = filters.filterAnvil(original);
            if (!original.equals(filtered) || renderColors) {
                meta.displayName(renderer.renderInput(player, filtered, MessageRenderer.ColorTarget.ANVIL));
                changed = true;
            }
        }
        if (meta.hasItemName()) {
            Component name = meta.itemName();
            String original = PlainTextComponentSerializer.plainText().serialize(name);
            String filtered = filters.filterAnvil(original);
            if (!original.equals(filtered) || renderColors) {
                meta.itemName(renderer.renderInput(player, filtered, MessageRenderer.ColorTarget.ANVIL));
                changed = true;
            }
        }
        if (changed) {
            ItemStack filteredResult = result.clone();
            filteredResult.setItemMeta(meta);
            event.setResult(filteredResult);
        }
    }
}
