package com.dirges.fxchat.bukkit.chat;

import com.dirges.fxchat.bukkit.config.CustomFunctionSettings;
import com.dirges.fxchat.bukkit.config.FunctionSettings;
import com.dirges.fxchat.bukkit.config.MessageService;
import com.dirges.fxchat.bukkit.function.ChatFunctionService;
import com.dirges.fxchat.bukkit.player.PlayerSessionManager;
import com.dirges.fxchat.bukkit.scheduler.SchedulerFacade;
import com.dirges.fxchat.common.protocol.MentionDirectoryPacket;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MentionPrivacyTest {
    private final PlayerSessionManager sessions = new PlayerSessionManager();
    private final SchedulerFacade scheduler = mock(SchedulerFacade.class);
    private final MessageService messages = mock(MessageService.class);
    private final FunctionSettings settings = FunctionSettings.load(
            new File("src/main/resources/functions.yml"), ignored -> { });
    private final ChatFunctionService functions = new ChatFunctionService(
            scheduler, sessions, messages, null, null, null, null,
            settings, new CustomFunctionSettings(List.of()));

    @BeforeEach
    void setUp() {
        when(messages.component(anyString(), anyMap())).thenReturn(Component.text("mention"));
        when(messages.component(anyString())).thenReturn(Component.text("hover"));
    }

    @Test
    void unknownRemotePlayerDoesNotCreateALinkOrConsumeCooldown() {
        Player sender = player("Viewer");
        Player visible = player("Visible");
        sessions.join(sender);
        sessions.join(visible);
        sessions.updateRemoteNames(Map.of(UUID.randomUUID(), "Unconfirmed"));

        var unknown = functions.prepare(sender, "hello @Unconfirmed");
        assertEquals("hello @Unconfirmed", unknown.source());
        assertTrue(unknown.tokens().isEmpty());
        assertTrue(unknown.mentionedPlayers().isEmpty());
        assertEquals(Set.of(visible.getUniqueId()), functions.prepare(sender, "@Visible").mentionedPlayers());
    }

    @Test
    void hiddenLocalPlayerIsPlainTextAndDoesNotPreventOtherMentions() {
        Player sender = player("Viewer");
        Player hidden = player("AlexHidden");
        Player visible = player("Alex");
        sessions.join(sender);
        sessions.join(hidden, false);
        sessions.join(visible);

        var processed = functions.prepare(sender, "@AlexHidden and @Alex");
        assertTrue(processed.source().startsWith("@AlexHidden and "));
        assertEquals(Set.of(visible.getUniqueId()), processed.mentionedPlayers());
        assertEquals(1, processed.tokens().size());
    }

    @Test
    void offlineNameWithVisiblePrefixStaysPlainText() {
        Player sender = player("Viewer");
        sessions.join(sender);
        sessions.join(player("Alex"));
        assertEquals("@AlexHidden", functions.prepare(sender, "@AlexHidden").source());
    }

    @Test
    void lateRemoteSnapshotCannotRestoreHiddenPlayer() {
        Player sender = player("Viewer");
        Player nextSender = player("Reader");
        UUID remote = UUID.randomUUID();
        sessions.join(sender);
        sessions.join(nextSender);
        Map<UUID, String> directory = Map.of(remote, "Remote");
        var visible = new MentionDirectoryPacket(1L, directory, Set.of(remote));
        assertTrue(sessions.updateRemoteDirectory(visible, true));
        assertEquals(Set.of(remote), functions.prepare(sender, "@Remote").mentionedPlayers());
        assertTrue(sessions.updateRemoteDirectory(new MentionDirectoryPacket(2L, directory, Set.of()), true));
        assertFalse(sessions.updateRemoteDirectory(visible, true));
        assertEquals("@Remote", functions.prepare(nextSender, "@Remote").source());
    }

    @Test
    void departedLocalPlayerDoesNotInheritVisibilityFromTheLocalBackend() {
        Player sender = player("Viewer");
        Player target = player("Cloaked");
        UUID id = target.getUniqueId();
        sessions.join(sender);
        sessions.join(target);
        Map<UUID, String> directory = Map.of(id, "Cloaked");
        sessions.updateRemoteDirectory(new MentionDirectoryPacket(1L, directory, Set.of()), true);
        sessions.quit(id);
        sessions.updateRemoteDirectory(new MentionDirectoryPacket(2L, directory, Set.of()), true);
        assertTrue(sessions.onlineNameIndex().containsKey("cloaked"));
        assertEquals("@Cloaked", functions.prepare(sender, "@Cloaked").source());
    }

    @Test
    void personalReminderChecksCurrentStateButAllReminderStillWorks() {
        Player recipient = player("Cloaked");
        UUID sender = UUID.randomUUID();
        sessions.join(recipient, false);
        Set<UUID> targets = Set.of(recipient.getUniqueId());

        functions.notifyMention(recipient, sender, "Viewer", targets, false);
        verify(messages, never()).sendActionBar(recipient, "function.mention-notify", Map.of("player", "Viewer"));
        functions.notifyMention(recipient, sender, "Viewer", Set.of(), true);
        verify(messages).sendActionBar(recipient, "function.mention-notify", Map.of("player", "Viewer"));
    }

    @Test
    void unloadWithdrawsOnlySentCompletionsBeforeHiddenReload() {
        Player viewer = player("Viewer");
        Player target = player("Herald");
        sessions.join(viewer);
        sessions.join(target);
        Set<String> received = new java.util.HashSet<>(Set.of("@Viewer", "foreign"));
        doAnswer(call -> {
            call.<Runnable>getArgument(1).run();
            return null;
        }).when(scheduler).executeAtEntity(any(), any());
        doAnswer(call -> received.addAll(call.getArgument(0))).when(viewer).addCustomChatCompletions(any());
        doAnswer(call -> received.removeAll(call.getArgument(0))).when(viewer).removeCustomChatCompletions(any());
        var original = new MentionCompletionService(scheduler, sessions, settings);
        original.refresh();
        assertTrue(received.contains("@Herald"));
        original.close();
        original.close();
        original.refresh();
        assertEquals(Set.of("@Viewer", "foreign"), received);
        verify(viewer).removeCustomChatCompletions(any());
        verify(viewer, never()).setCustomChatCompletions(any());

        sessions.updateMentionable(target, false);
        var reloaded = new MentionCompletionService(scheduler, sessions, settings);
        reloaded.refresh();
        assertFalse(received.contains("@Herald"));
        assertTrue(received.contains("@all"));
        sessions.updateMentionable(target, true);
        reloaded.refresh();
        assertTrue(received.contains("@Herald"));
    }

    @Test
    void unloadUsesLastSentListEvenWithPendingRefreshAndQuit() {
        Player viewer = player("Viewer");
        Player target = player("Herald");
        sessions.join(viewer);
        sessions.join(target);
        var pending = new java.util.ArrayList<Runnable>();
        doAnswer(call -> pending.add(call.getArgument(1))).when(scheduler).executeAtEntity(any(), any());
        var service = new MentionCompletionService(scheduler, sessions, settings);
        service.refresh();
        pending.forEach(Runnable::run);
        pending.clear();
        sessions.quit(target.getUniqueId());
        service.forget(target.getUniqueId());
        sessions.join(player("Late"));
        service.refresh();
        service.close();
        pending.forEach(Runnable::run);
        verify(viewer).removeCustomChatCompletions(argThat(values ->
                Set.copyOf(values).equals(Set.of("@Herald", "@all", "@所有人"))));
        verify(viewer).addCustomChatCompletions(any());
        verify(target, never()).removeCustomChatCompletions(any());
    }

    @Test
    void failedWithdrawalDoesNotAbortOtherViewersOrPluginShutdown() {
        Player broken = player("Broken");
        Player viewer = player("Viewer");
        sessions.join(broken);
        sessions.join(viewer);
        doAnswer(call -> {
            call.<Runnable>getArgument(1).run();
            return null;
        }).when(scheduler).executeAtEntity(any(), any());
        doAnswer(call -> { throw new IllegalStateException("connection unavailable"); })
                .when(broken).removeCustomChatCompletions(any());
        var service = new MentionCompletionService(scheduler, sessions, settings);
        service.refresh();
        service.close();
        verify(broken).removeCustomChatCompletions(any());
        verify(viewer).removeCustomChatCompletions(any());
    }

    @Test
    void completionListWithdrawsAnAdvertisedNameOnHideAndRestoresItOnShow() {
        Player viewer = player("Viewer");
        Player target = player("Cloaked");
        sessions.join(viewer);
        sessions.join(target);
        Set<String> received = new java.util.HashSet<>();
        doAnswer(call -> {
            call.<Runnable>getArgument(1).run();
            return null;
        }).when(scheduler).executeAtEntity(any(), any());
        doAnswer(call -> received.addAll(call.getArgument(0))).when(viewer).addCustomChatCompletions(any());
        doAnswer(call -> received.removeAll(call.getArgument(0))).when(viewer).removeCustomChatCompletions(any());
        var completions = new MentionCompletionService(scheduler, sessions, settings);
        completions.refresh();
        assertTrue(received.contains("@Cloaked"));

        sessions.updateMentionable(target, false);
        completions.refresh();
        assertFalse(received.contains("@Cloaked"));
        assertTrue(received.contains("@all"));

        sessions.updateMentionable(target, true);
        completions.refresh();
        assertTrue(received.contains("@Cloaked"));
        var disabled = new FunctionSettings(
                new FunctionSettings.Mention(false, "", true, false, 0, null),
                settings.mentionAll(), settings.itemShow(), settings.inventoryShow(),
                settings.enderChestShow(), settings.containerShow());
        completions.updateSettings(disabled);
        assertFalse(received.contains("@Cloaked"));
        assertTrue(received.contains("@all"));
    }

    private static Player player(String name) {
        Player player = mock(Player.class);
        when(player.getName()).thenReturn(name);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.hasPermission("fxchat.function.mention")).thenReturn(true);
        when(player.isOnline()).thenReturn(true);
        return player;
    }
}
