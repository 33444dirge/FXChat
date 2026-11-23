package com.dirges.fxchat.bukkit.render;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import org.bukkit.entity.Player;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MessageRendererTest {
    private final MessageRenderer renderer = new MessageRenderer(null, null);

    @ParameterizedTest
    @EnumSource(MessageRenderer.ColorTarget.class)
    void individualMiniMessagePermissionWorksWithoutParent(MessageRenderer.ColorTarget target) {
        Player player = mock(Player.class);
        String permission = "fxchat.color." + target.name().toLowerCase(Locale.ROOT) + ".minimessages.shadow-color";
        when(player.hasPermission(permission)).thenReturn(true);

        assertTrue(renderer.hasAnyColorPermission(player, target));
        assertTrue(renderer.hasMiniMessagePermission(player, target));
        assertEquals(Component.text("text").shadowColor(ShadowColor.fromHexString("#11223344")),
                renderer.renderInput(player, "<shadow:#11223344>text</shadow>", target));
        assertEquals(Component.text("<red>text</red>"), renderer.renderInput(player, "<red>text</red>", target));
    }

    @ParameterizedTest
    @EnumSource(MessageRenderer.ColorTarget.class)
    void noPermissionsKeepTagsLiteral(MessageRenderer.ColorTarget target) {
        Player player = mock(Player.class);
        assertFalse(renderer.hasAnyColorPermission(player, target));
        assertFalse(renderer.hasMiniMessagePermission(player, target));
        String input = "<shadow:#11223344>text</shadow><key:key.jump><insert:value>text</insert>";
        assertEquals(Component.text(input), renderer.renderInput(player, input, target));
    }

    @ParameterizedTest
    @EnumSource(MessageRenderer.ColorTarget.class)
    void parentPermissionStillAllowsStandardTags(MessageRenderer.ColorTarget target) {
        Player player = mock(Player.class);
        when(player.hasPermission("fxchat.color." + target.name().toLowerCase(Locale.ROOT) + ".minimessages"))
                .thenReturn(true);
        assertEquals(Component.keybind("key.jump"), renderer.renderInput(player, "<key:key.jump>", target));
        assertEquals(Component.text("text").insertion("value"),
                renderer.renderInput(player, "<insert:value>text</insert>", target));
        assertEquals(Component.text("text").color(NamedTextColor.RED),
                renderer.renderInput(player, "<red>text</red>", target));
    }
}
