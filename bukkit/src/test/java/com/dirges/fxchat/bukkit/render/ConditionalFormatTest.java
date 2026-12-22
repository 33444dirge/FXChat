package com.dirges.fxchat.bukkit.render;

import com.dirges.fxchat.bukkit.config.Settings;
import com.dirges.fxchat.bukkit.function.ChatFunctionService;
import com.dirges.fxchat.bukkit.hook.PapiHook;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConditionalFormatTest {
    private static final String TITLE = "%playertitle_raw_text_use%";
    private static final String TITLE_ID = "%playertitle_use_id%";
    private static final String TITLE_BLOCK = "<if-not-empty:" + TITLE + "><reset><white><!bold>『<reset>"
            + TITLE + "<reset><white><!bold>』<reset> </if-not-empty>";
    private static final String BASE = "%memberbadge_prefix%{player} » {message}";
    private final Player player = mock(Player.class);
    private final PapiHook papi = mock(PapiHook.class);
    private final ChatFunctionService functions = mock(ChatFunctionService.class);
    private final Settings settings = new Settings("test", false, 0, 0, 1, 256, "public", "private", "!",
            "public", List.of(), Map.of(), "", "", "", null, "en_US", false, true);
    private final MessageRenderer renderer = new MessageRenderer(papi, functions);

    @BeforeEach
    void setUp() {
        when(player.getName()).thenReturn("Steve");
        when(functions.prepare(eq(player), anyString())).thenAnswer(call ->
                new ChatFunctionService.PreparedMessage(call.getArgument(1), List.of(), Set.of(), false, Map.of()));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "　", "%playertitle_raw_text_use%", "&c&l<reset>", "<gold><bold></bold></gold>"})
    void absentTitleLeavesBadgeAndPlayerName(String title) {
        expandTitle(title);
        assertEquals("[VIP] Steve » 你好", render(TITLE_BLOCK + BASE, "你好", List.of()));
    }

    @Test
    void failedExpansionOnlyHidesItsCondition() {
        expandTitle(TITLE);
        when(papi.expand(player, TITLE)).thenThrow(new IllegalStateException("test expansion failed"));
        assertEquals("[VIP] Steve » 你好", render(TITLE_BLOCK + BASE, "你好", List.of()));
    }

    @Test
    void fallbackTitleNeedsAnEquippedTitleId() {
        expandTitle("&7萌新");
        String guardedTitle = TITLE_BLOCK.replace("<if-not-empty:" + TITLE, "<if-not-empty:" + TITLE_ID + "," + TITLE);
        assertEquals("[VIP] Steve » 你好", render(guardedTitle + BASE, "你好", List.of()));

        expandTitle("&d&l繁星");
        when(papi.expand(player, TITLE_ID)).thenReturn("23");
        assertEquals("『繁星』 [VIP] Steve » 你好", render(guardedTitle + BASE, "你好", List.of()));
    }

    @Test
    void titleIsEvaluatedOnceForMultipleBlocksAndTheSelectedWorldFormat() {
        expandTitle("&d&l繁星");
        World world = mock(World.class);
        when(player.getWorld()).thenReturn(world);
        when(world.getName()).thenReturn("worlds_xingyu");
        var starWorld = new Settings.FormatRule(List.of("worlds_xingyu"), List.of(),
                "[星域]" + TITLE_BLOCK + TITLE_BLOCK + BASE, "", "");
        assertEquals("[星域]『繁星』 『繁星』 [VIP] Steve » 你好",
                render("default format", "你好", List.of(starWorld)));
        verify(papi).expand(player, TITLE);
    }

    @Test
    void playerMessageDoesNotExecuteConditions() {
        expandTitle("");
        String literal = "<if-not-empty:%body_test%>『保留』</if-not-empty>";
        assertEquals("[VIP] Steve » " + literal, render(TITLE_BLOCK + BASE, literal, List.of()));
    }

    @Test
    void malformedConditionDoesNotHideTheMessage() {
        expandTitle("");
        assertEquals("[VIP] Steve » 你好", render("<if-not-empty:" + TITLE + ">" + BASE, "你好", List.of()));
    }

    private void expandTitle(String title) {
        when(papi.expand(eq(player), anyString())).thenAnswer(call -> {
            String input = call.getArgument(1);
            if (input.equals(TITLE)) {
                return title;
            }
            return input.replace(TITLE, title == null ? TITLE : title).replace("%memberbadge_prefix%", "[VIP] ");
        });
    }

    private String render(String template, String body, List<Settings.FormatRule> rules) {
        var channel = new Settings.ChannelSettings("public", "", 0, false, List.of(), template, "", "", rules);
        return PlainTextComponentSerializer.plainText()
                .serialize(renderer.render(player, settings, channel, body, false).component());
    }
}
