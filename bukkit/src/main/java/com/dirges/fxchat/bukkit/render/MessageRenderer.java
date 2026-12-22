package com.dirges.fxchat.bukkit.render;

import com.dirges.fxchat.bukkit.config.Settings;
import com.dirges.fxchat.bukkit.function.ChatFunctionService;
import com.dirges.fxchat.bukkit.hook.PapiHook;
import com.dirges.fxchat.bukkit.text.MessageColorParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.EnumSet;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

public final class MessageRenderer {
    private static final String PLAYER_TAG = "fxchat_player";
    private static final String SENDER_TAG = "fxchat_sender";
    private static final String TARGET_TAG = "fxchat_target";
    private static final String SERVER_TAG = "fxchat_server";
    private static final String CHANNEL_TAG = "fxchat_channel";
    private static final String MESSAGE_TAG = "fxchat_message";

    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    private final PapiHook papi;
    private final ChatFunctionService functions;
    private final Consumer<String> warning;
    private final Set<String> warnedFormats = ConcurrentHashMap.newKeySet();

    public MessageRenderer(PapiHook papi, ChatFunctionService functions) {
        this(papi, functions, ignored -> { });
    }

    public MessageRenderer(PapiHook papi, ChatFunctionService functions, Consumer<String> warning) {
        this.papi = papi;
        this.functions = functions;
        this.warning = warning;
    }

    public RenderedMessage render(
            Player player, Settings settings, Settings.ChannelSettings channel, String message, boolean protectedInput
    ) {
        PreparedBody prepared = prepareBody(player, message);
        Component component = renderFormat(
                player, settings, channel.id(), resolveFormat(player, channel), prepared.body(), null);
        return new RenderedMessage(
                component,
                prepared.expansion().mentionedPlayers(),
                prepared.expansion().mentionAll(),
                prepared.expansion().showcases()
        );
    }

    /** Only expand the server's template. The body must not invoke functions, PAPI or MiniMessage. */
    public Component renderLiteral(Player player, Settings settings, Settings.ChannelSettings channel, String body) {
        return renderFormat(player, settings, channel.id(), resolveFormat(player, channel), Component.text(body), null);
    }

    public Component renderPrivateLiteral(Player player, Settings settings, String targetName, String body) {
        return renderFormat(player, settings, "private", settings.privateSenderFormat(), Component.text(body), targetName);
    }

    public PrivateRenderedMessage renderPrivate(
            Player player,
            Settings settings,
            String message,
            String senderFormat,
            String receiverFormat,
            String spyFormat,
            String targetName,
            boolean protectedInput
    ) {
        PreparedBody prepared = prepareBody(player, message);
        return new PrivateRenderedMessage(
                renderFormat(player, settings, "private", senderFormat, prepared.body(), targetName),
                renderFormat(player, settings, "private", receiverFormat, prepared.body(), targetName),
                renderFormat(player, settings, "private", spyFormat, prepared.body(), targetName),
                prepared.expansion().mentionedPlayers(),
                prepared.expansion().mentionAll(),
                prepared.expansion().showcases()
        );
    }

    public Component renderInput(Player player, String message, ColorTarget target) {
        return deserialize(prepareInput(player, message, target), TagResolver.empty());
    }

    public String prepareInput(Player player, String message, ColorTarget target) {
        String result = message == null ? "" : message;
        boolean legacy = hasColorPermission(player, target, "legacy");
        result = MessageColorParser.filterMiniMessage(result, miniFeatures(player, target));
        EnumSet<MessageColorParser.LegacyFeature> legacyFeatures = legacyFeatures(player, target);
        result = MessageColorParser.convert(result, legacyFeatures);
        return legacy ? result : MessageColorParser.neutralizeSectionSigns(result);
    }

    public boolean hasAnyColorPermission(Player player, ColorTarget target) {
        return !legacyFeatures(player, target).isEmpty() || hasMiniMessagePermission(player, target);
    }

    public boolean hasMiniMessagePermission(Player player, ColorTarget target) {
        return !miniFeatures(player, target).isEmpty();
    }

    public boolean hasColorPermission(Player player, ColorTarget target, String syntax) {
        String base = "fxchat.color." + target.permissionSegment();
        int separator = syntax.indexOf('.');
        String family = separator < 0 ? syntax : syntax.substring(0, separator);
        return player.hasPermission(base + ".*")
                || player.hasPermission(base + "." + family)
                || player.hasPermission(base + "." + family + ".*")
                || player.hasPermission(base + "." + syntax);
    }

    private EnumSet<MessageColorParser.LegacyFeature> legacyFeatures(Player player, ColorTarget target) {
        EnumSet<MessageColorParser.LegacyFeature> result = EnumSet.noneOf(MessageColorParser.LegacyFeature.class);
        for (MessageColorParser.LegacyFeature feature : MessageColorParser.LegacyFeature.values()) {
            if (hasColorPermission(player, target, "legacy." + feature.name().toLowerCase(Locale.ROOT))) result.add(feature);
        }
        return result;
    }

    private EnumSet<MessageColorParser.MiniFeature> miniFeatures(Player player, ColorTarget target) {
        EnumSet<MessageColorParser.MiniFeature> result = EnumSet.noneOf(MessageColorParser.MiniFeature.class);
        for (MessageColorParser.MiniFeature feature : MessageColorParser.MiniFeature.values()) {
            if (hasColorPermission(player, target, "minimessages." + feature.name().toLowerCase(Locale.ROOT).replace('_', '-'))) {
                result.add(feature);
            }
        }
        return result;
    }

    private PreparedBody prepareBody(Player player, String message) {
        String bodySource = message;
        if (papi != null) {
            bodySource = papi.expand(player, bodySource);
        }
        // Match functions before message-format handling, like TrChat's internal variable pipeline.
        ChatFunctionService.PreparedMessage functionExpansion = functions.prepare(player, bodySource);
        String parsedSource = prepareInput(player, functionExpansion.source(), ColorTarget.CHAT);
        TagResolver.Builder bodyResolvers = TagResolver.builder();
        for (ChatFunctionService.Token token : functionExpansion.tokens()) {
            bodyResolvers = bodyResolvers.resolver(Placeholder.component(token.key(), token.component()));
            parsedSource = parsedSource.replace(ChatFunctionService.tokenMarker(token.key()), "<" + token.key() + ">");
        }
        return new PreparedBody(
                functionExpansion,
                deserialize(parsedSource, bodyResolvers.build())
        );
    }

    private String resolveFormat(Player player, Settings.ChannelSettings channel) {
        List<Settings.FormatRule> rules = channel.dynamicFormats();
        if (rules.isEmpty()) {
            return channel.format();
        }
        String worldName = player.getWorld().getName();
        for (Settings.FormatRule rule : rules) {
            if (matches(rule, player, worldName)) {
                if (!rule.format().isBlank()) {
                    return rule.format();
                }
                return rule.prefix() + channel.format() + rule.suffix();
            }
        }
        return channel.format();
    }

    private static boolean matches(Settings.FormatRule rule, Player player, String worldName) {
        if (!rule.worlds().isEmpty()
                && rule.worlds().stream().noneMatch(name -> name.equalsIgnoreCase(worldName))) {
            return false;
        }
        for (String permission : rule.permissions()) {
            if (!player.hasPermission(permission)) {
                return false;
            }
        }
        return true;
    }

    private Component renderFormat(
            Player player,
            Settings settings,
            String channel,
            String formatTemplate,
            Component body,
            String targetName
    ) {
        Function<String, String> placeholders = papi == null ? Function.identity() : text -> papi.expand(player, text);
        String format = FormatConditions.expand(miniMessageFormat(formatTemplate), placeholders, () -> {
            if (warnedFormats.add(channel)) {
                warning.accept("Invalid if-not-empty block in the format for FXChat channel '" + channel + "'.");
            }
        });
        format = MessageColorParser.convert(format);

        TagResolver formatResolvers = TagResolver.builder()
                .resolver(Placeholder.component(MESSAGE_TAG, body))
                .resolver(Placeholder.unparsed(PLAYER_TAG, player.getName()))
                .resolver(Placeholder.unparsed(SENDER_TAG, player.getName()))
                .resolver(Placeholder.unparsed(TARGET_TAG, targetName == null ? "" : targetName))
                .resolver(Placeholder.unparsed(SERVER_TAG, settings.serverName()))
                .resolver(Placeholder.unparsed(CHANNEL_TAG, channel))
                .build();
        return deserialize(format, formatResolvers);
    }

    private static String miniMessageFormat(String template) {
        String format = template == null ? "{message}" : template;
        return format
                .replace("{player}", tag(PLAYER_TAG))
                .replace("{sender}", tag(SENDER_TAG))
                .replace("{target}", tag(TARGET_TAG))
                .replace("{server}", tag(SERVER_TAG))
                .replace("{channel}", tag(CHANNEL_TAG))
                .replace("{message}", tag(MESSAGE_TAG));
    }

    private static String tag(String name) {
        return "<" + name + ">";
    }

    private Component deserialize(String source, TagResolver resolver) {
        try {
            return miniMessage.deserialize(source, resolver);
        } catch (RuntimeException exception) {
            return Component.text(source);
        }
    }

    public record RenderedMessage(
            Component component,
            Set<UUID> mentionedPlayers,
            boolean mentionAll,
            Map<String, String> showcases
    ) {
    }

    public record PrivateRenderedMessage(
            Component senderComponent,
            Component receiverComponent,
            Component spyComponent,
            Set<UUID> mentionedPlayers,
            boolean mentionAll,
            Map<String, String> showcases
    ) {
    }

    private record PreparedBody(ChatFunctionService.PreparedMessage expansion, Component body) {
    }

    public enum ColorTarget {
        CHAT("chat"),
        ANVIL("anvil"),
        SIGN("sign");

        private final String permissionSegment;

        ColorTarget(String permissionSegment) {
            this.permissionSegment = permissionSegment;
        }

        private String permissionSegment() {
            return permissionSegment;
        }
    }
}
