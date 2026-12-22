package com.dirges.fxchat.bukkit.chat;

import com.dirges.fxchat.bukkit.FXChatBukkit;
import com.dirges.fxchat.bukkit.api.CustomChannel;
import com.dirges.fxchat.bukkit.api.FXChatApi;
import com.dirges.fxchat.bukkit.api.event.FXChatSendEvent;
import com.dirges.fxchat.bukkit.config.MessageService;
import com.dirges.fxchat.bukkit.config.Settings;
import com.dirges.fxchat.bukkit.function.ChatFunctionService;
import com.dirges.fxchat.bukkit.hook.CustomNameplatesHook;
import com.dirges.fxchat.bukkit.moderation.*;
import com.dirges.fxchat.bukkit.player.*;
import com.dirges.fxchat.bukkit.proxy.BukkitProxyTransport;
import com.dirges.fxchat.bukkit.render.MessageRenderer;
import com.dirges.fxchat.bukkit.scheduler.SchedulerFacade;
import com.dirges.fxchat.bukkit.script.ChatScriptService;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.*;
import org.mockito.MockedStatic;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CustomChannelTest {
    private final FXChatBukkit plugin = mock(FXChatBukkit.class);
    private final Plugin owner = mock(Plugin.class);
    private final SchedulerFacade scheduler = mock(SchedulerFacade.class);
    private final PlayerSessionManager sessions = new PlayerSessionManager();
    private final MessageService messages = mock(MessageService.class);
    private final MuteService mutes = mock(MuteService.class);
    private final ChatFilterService filters = mock(ChatFilterService.class);
    private final MessageRenderer renderer = mock(MessageRenderer.class);
    private final BukkitProxyTransport transport = mock(BukkitProxyTransport.class);
    private final CustomNameplatesHook bubbles = mock(CustomNameplatesHook.class);
    private final ChatFunctionService functions = mock(ChatFunctionService.class);
    private final PrivateSpyService spies = mock(PrivateSpyService.class);
    private final ChatScriptService scripts = mock(ChatScriptService.class);
    private final List<Player> externalLeaves = new ArrayList<>();
    private final Map<UUID,String> groups = new HashMap<>();
    private final List<Runnable> deliveries = new ArrayList<>();
    // Bukkit Location holds its world weakly. Keep the fixture alive for the test.
    private final World world = mock(World.class);
    private ChatService chat;
    private FXChatApi.Registration registration;
    private Player sender, member, outsider;
    private MockedStatic<Bukkit> bukkit;

    private Settings settings() {
        return settings(true);
    }

    private Settings settings(boolean shadowMute) {
        var channel = new Settings.ChannelSettings("public", "", 0, true, List.of("g"),
                "{player}: {message}", "", "", List.of());
        return new Settings("server", true, 0, 0, 1, 256, "public", "private", "!", "public",
                List.of(), Map.of("public", channel), "", "", "", null, "en_US", false, shadowMute);
    }

    private Player player(String name) {
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getName()).thenReturn(name);
        when(player.isOnline()).thenReturn(true);
        when(player.hasPermission(anyString())).thenReturn(true);
        when(player.getLocation()).thenReturn(new Location(world, 0, 64, 0));
        sessions.join(player);
        return player;
    }

    @BeforeEach void setup() {
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(mutes.personal(any())).thenReturn(MuteService.PersonalMute.CLEAR);
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
        when(owner.isEnabled()).thenReturn(true);
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getAnonymousLogger());
        doAnswer(call -> { deliveries.add(call.getArgument(1)); return null; })
                .when(scheduler).executeAtEntity(any(), any());
        when(filters.checkChat(anyString(), any(), any())).thenAnswer(call ->
                new ChatFilterService.Check(false, false, call.getArgument(0)));
        when(renderer.render(any(), any(), any(), anyString(), anyBoolean())).thenReturn(
                new MessageRenderer.RenderedMessage(Component.text("message"), Set.of(), false, Map.of()));
        chat = new ChatService(plugin, scheduler, messages, settings(), sessions, renderer,
                functions, scripts, transport, externalLeaves::add,
                bubbles, mutes, spies, mock(IgnoreService.class),
                mock(PlayerChannelService.class), filters);
        sender = player("sender"); member = player("member"); outsider = player("outsider");
        groups.put(sender.getUniqueId(), "island-a"); groups.put(member.getUniqueId(), "island-a");
        groups.put(outsider.getUniqueId(), "island-b");
        registration = chat.registerChannel(owner,
                new CustomChannel("island", List.of("ic"), "", "{message}", groups::get));
        assertTrue(chat.enterChannel(sender, "ic"));
        clearInvocations(scripts); // Channel selection triggers a separate switch script.
        externalLeaves.clear();
    }

    @AfterEach void cleanup() { bukkit.close(); }
    private void deliver() { List.copyOf(deliveries).forEach(Runnable::run); deliveries.clear(); }

    @Test void routesOnlyToSameIslandThroughNormalPipeline() {
        chat.handleChat(sender, "hello"); deliver();
        verify(sender).sendMessage(Component.text("message"));
        verify(member).sendMessage(Component.text("message"));
        verify(outsider, never()).sendMessage(any(Component.class));
        verify(filters).checkChat(eq("hello"), any(), any());
        assertEquals(List.of(sender), externalLeaves);
        verifyNoInteractions(transport, bubbles);
    }

    private void hideWord() {
        when(filters.checkChat(eq("word"), any(), any())).thenReturn(new ChatFilterService.Check(true, true, "****"));
        when(renderer.renderLiteral(eq(sender), any(), any(), eq("word"))).thenReturn(Component.text("word"));
    }

    @Test void receiptRemainsPrivateAcrossReloadAndPrefixIsNotPartOfTheBody() {
        hideWord();
        var input = chat.prepareIncoming("!  word");
        assertTrue(input.selfOnly());
        assertEquals("public", input.prefixChannel());
        when(filters.checkChat(eq("word"), any(), any())).thenReturn(new ChatFilterService.Check(false, false, "word"));
        chat.updateSettings(settings());
        chat.handleIncoming(sender, input, false);
        deliver();
        verify(sender).sendMessage(Component.text("word"));
        assertTrue(externalLeaves.isEmpty());
        verify(member, never()).sendMessage(any(Component.class));
        verify(Bukkit.getPluginManager(), never()).callEvent(any());
        verifyNoInteractions(transport, bubbles, scripts);
    }

    @Test void customChannelWordHitChecksMembershipAndDoesNotDispatch() {
        hideWord();
        chat.handleChannelAlias(sender, "island", "word");
        groups.remove(sender.getUniqueId());
        chat.handleChat(sender, "word");
        deliver();
        verify(sender, times(1)).sendMessage(Component.text("word"));
        verify(messages).send(sender, "chat.channel-no-permission");
        verify(Bukkit.getPluginManager(), never()).callEvent(any());
        verifyNoInteractions(transport, bubbles, scripts);
        assertTrue(deliveries.isEmpty());
    }

    @Test void eventEditedIntoWordIsRecheckedAndCancellationIsRespected() {
        hideWord();
        PluginManager manager = Bukkit.getPluginManager();
        doAnswer(call -> {
            FXChatSendEvent event = call.getArgument(0);
            if (event.getMessage().equals("cancel")) event.setCancelled(true);
            event.setMessage("word");
            return null;
        }).when(manager).callEvent(any(FXChatSendEvent.class));
        chat.handleChannelAlias(sender, "public", "clean");
        chat.handleChat(sender, "cancel");
        deliver();
        verify(sender, times(1)).sendMessage(Component.text("word"));
        verify(member, never()).sendMessage(any(Component.class));
        verifyNoInteractions(transport, bubbles, scripts);
    }

    @Test void wordHitDoesNotOverrideMuteOrCreateReplyTarget() {
        hideWord();
        when(renderer.renderPrivateLiteral(eq(sender), any(), eq("member"), eq("word")))
                .thenReturn(Component.text("private"));
        chat.sendPrivateMessage(sender, "member", "word");
        chat.replyPrivateMessage(sender, "clean");
        chat.replyPrivateMessage(member, "clean");
        verify(messages).send(sender, "private.no-reply");
        verify(messages).send(member, "private.no-reply");
        verify(sender).sendMessage(Component.text("private"));
        assertTrue(externalLeaves.isEmpty());
        when(mutes.personal(sender.getUniqueId())).thenReturn(MuteService.PersonalMute.PENDING);
        chat.handleChat(sender, "word");
        verify(messages).send(sender, "chat.checking-status");
        verify(renderer, never()).renderLiteral(any(), any(), any(), any());
        verifyNoInteractions(transport, bubbles, scripts);
        verify(mutes, never()).save(any(), any(), any());
    }

    @Test void revokedMembershipIsCheckedAtDelivery() {
        chat.handleChat(sender, "hello"); groups.remove(member.getUniqueId()); deliver();
        verify(member, never()).sendMessage(any(Component.class));
    }

    @Test void senderChangingIslandBeforeDeliveryCancelsOldAudience() {
        chat.handleChat(sender, "hello"); groups.put(sender.getUniqueId(), "island-b"); deliver();
        verify(member, never()).sendMessage(any(Component.class));
        verify(outsider, never()).sendMessage(any(Component.class));
    }

    @Test void removedSenderCannotLeakToPublicChat() {
        groups.remove(sender.getUniqueId()); chat.handleChat(sender, "secret"); deliver();
        assertTrue(deliveries.isEmpty()); verifyNoInteractions(renderer, transport, bubbles);
        verify(messages).send(sender, "chat.channel-no-permission");
    }

    @Test void registrationCloseCancelsQueuedMessagesAndStaleSelection() {
        chat.handleChat(sender, "hello"); registration.close(); deliver();
        verify(member, never()).sendMessage(any(Component.class));
        clearInvocations(renderer); chat.handleChat(sender, "secret");
        verifyNoInteractions(renderer);
    }

    @Test void reloadKeepsChannelAndEnteringIsIdempotent() {
        chat.updateSettings(settings());
        assertEquals("island", chat.channelAlias("ic"));
        assertNull(chat.channelAlias("island")); // preserve /island owned by StarryIsland
        assertTrue(chat.enterChannel(sender, "ic")); assertEquals("island", chat.activeChannel(sender));
        assertTrue(chat.leaveChannel(sender)); assertEquals("public", chat.activeChannel(sender));
    }

    @Test void repeatingChannelCommandTogglesBackToPublicAndCanEnterAgain() {
        chat.handleChannelAlias(sender, chat.channelAlias("ic"), "");
        assertEquals("public", chat.activeChannel(sender));
        chat.handleChannelAlias(sender, chat.channelAlias("ic"), "");
        assertEquals("island", chat.activeChannel(sender));
        chat.updateSettings(settings());
        chat.handleChannelAlias(sender, chat.channelAlias("ic"), "");
        assertEquals("public", chat.activeChannel(sender));
    }

    @Test void channelCommandWithMessageDoesNotToggleSelectedChannel() {
        chat.handleChannelAlias(sender, chat.channelAlias("ic"), "hello");
        assertEquals("island", chat.activeChannel(sender));
        assertTrue(chat.leaveChannel(sender));
        chat.handleChannelAlias(sender, chat.channelAlias("ic"), "hello again");
        assertEquals("public", chat.activeChannel(sender));
    }

    @Test void ownerDisableUnregistersAndUnknownPlayersCannotEnter() {
        groups.remove(outsider.getUniqueId()); assertFalse(chat.enterChannel(outsider, "ic"));
        chat.unregisterChannels(owner); assertNull(chat.channelAlias("ic"));
    }

    @Test void muteStillApplies() {
        when(mutes.global()).thenReturn(new GlobalMuteRecord("reason", "admin", 1, 0));
        chat.handleChat(sender, "secret"); verifyNoInteractions(renderer);
    }

    @Test void unconfirmedSessionCannotSendPublicPrivateOrChannelMessages() {
        when(mutes.personal(sender.getUniqueId())).thenReturn(MuteService.PersonalMute.PENDING);
        chat.handleChat(sender, "chat");
        chat.handleChannelAlias(sender, "public", "public");
        chat.sendPrivateMessage(sender, "member", "dm");
        sessions.selectPrivateTarget(sender.getUniqueId(), sessions.onlineNameIndex().get("member"));
        chat.handleChat(sender, "private");
        verify(messages, times(4)).send(sender, "chat.checking-status");
        verifyNoInteractions(renderer, bubbles, transport);
        verify(Bukkit.getPluginManager(), never()).callEvent(any());
        assertTrue(deliveries.isEmpty());
    }

    private void muteSender() {
        UUID id = sender.getUniqueId();
        when(mutes.personal(id)).thenReturn(new MuteService.PersonalMute(false,
                new MuteRecord(id, "sender", "reason", "admin", 1, 0)));
    }

    @Test void shadowMuteEchoesPublicAndCustomChannelsWithoutPublishing() {
        muteSender();
        chat.handleChat(sender, "first");
        chat.handleChannelAlias(sender, "public", "second");
        chat.handleChat(sender, "!third");
        deliver();
        verify(sender, times(3)).sendMessage(Component.text("message"));
        verify(member, never()).sendMessage(any(Component.class));
        verify(outsider, never()).sendMessage(any(Component.class));
        verify(Bukkit.getPluginManager(), never()).callEvent(any());
        verify(functions, never()).notifyMention(any(), any(), any(), any(), anyBoolean());
        verifyNoInteractions(transport, bubbles, messages);
    }

    @Test void expirationBeforeEntityTaskDoesNotPublishAnAlreadySuppressedMessage() {
        muteSender();
        boolean shadow = chat.personalMute(sender.getUniqueId()).record() != null;
        assertTrue(shadow);
        when(mutes.personal(sender.getUniqueId())).thenReturn(MuteService.PersonalMute.CLEAR);
        chat.handleChat(sender, "hidden", shadow);
        deliver();
        verify(sender).sendMessage(Component.text("message"));
        verify(member, never()).sendMessage(any(Component.class));
        assertNull(chat.personalMute(sender.getUniqueId()).record());
        chat.handleChat(sender, "visible");
        deliver();
        verify(member).sendMessage(Component.text("message"));
    }

    @Test void shadowPrivateMessagesOnlyUpdateTheSendersReplyTarget() {
        muteSender();
        Set<UUID> spyIds = Set.of(outsider.getUniqueId());
        when(spies.enabled()).thenReturn(spyIds);
        Set<UUID> mentioned = Set.of(member.getUniqueId());
        when(renderer.renderPrivate(any(), any(), anyString(), anyString(), anyString(), anyString(),
                eq("member"), anyBoolean())).thenReturn(new MessageRenderer.PrivateRenderedMessage(
                Component.text("out"), Component.text("in"), Component.text("spy"),
                mentioned, true, Map.of()));
        chat.sendPrivateMessage(sender, "member", "first");
        chat.replyPrivateMessage(sender, "second");
        sessions.selectPrivateTarget(sender.getUniqueId(), sessions.onlineNameIndex().get("member"));
        chat.handleChat(sender, "third");
        deliver();
        verify(sender, times(3)).sendMessage(Component.text("out"));
        verify(member, never()).sendMessage(any(Component.class));
        verify(outsider, never()).sendMessage(any(Component.class));
        verify(functions, never()).notifyMention(any(), any(), any(), any(), anyBoolean());
        verifyNoInteractions(transport, messages);
        chat.replyPrivateMessage(member, "reply");
        verify(messages).send(member, "private.no-reply");
    }

    @Test void globalMuteTakesPrecedenceAndReloadCanRestorePersonalWarning() {
        muteSender();
        when(mutes.global()).thenReturn(new GlobalMuteRecord("global", "admin", 1, 0));
        chat.handleChat(sender, "global");
        chat.sendPrivateMessage(sender, "member", "private");
        verify(messages, times(2)).send(eq(sender), eq("muteall.muted"), anyMap());
        when(mutes.global()).thenReturn(null);
        chat.updateSettings(settings(false));
        chat.handleChat(sender, "public");
        chat.sendPrivateMessage(sender, "member", "private");
        verify(messages, times(2)).send(eq(sender), eq("mute.muted"), anyMap());
        verifyNoInteractions(renderer, transport, bubbles);
    }
    @Test void cancelledSendEventDoesNotDeliver() {
        PluginManager manager = Bukkit.getPluginManager();
        doAnswer(call -> {
            ((com.dirges.fxchat.bukkit.api.event.FXChatSendEvent) call.getArgument(0)).setCancelled(true);
            return null;
        }).when(manager).callEvent(any());
        chat.handleChat(sender, "secret");
        verifyNoInteractions(renderer, transport, bubbles);
    }

    @Test void reloadRejectsFileChannelThatConflictsWithRegistration() {
        var conflict = new Settings.ChannelSettings("island", "", 0, true, List.of(),
                "{message}", "", "", List.of());
        assertThrows(IllegalArgumentException.class,
                () -> chat.updateSettings(settings().withChannels(Map.of("island", conflict))));
        assertEquals("island", chat.channelAlias("ic"));
    }

}
