package com.dirges.fxchat.bukkit.config;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

public record Settings(
        String serverName,
        boolean proxyEnabled,
        long cooldownMillis,
        long antiRepeatWindowMillis,
        double antiRepeatSimilarity,
        int maxMessageLength,
        String defaultChannel,
        String privateChannel,
        String globalPrefix,
        String prefixChannel,
        List<FilterRule> filters,
        Map<String, ChannelSettings> channels,
        String privateSenderFormat,
        String privateReceiverFormat,
        String privateSpyFormat,
        PrivateCommandSettings privateCommands,
        String language,
        boolean debug,
        boolean shadowMute
) {
    public Settings {
        filters = List.copyOf(filters);
        channels = Map.copyOf(channels);
    }

    public Settings withChannels(Map<String, ChannelSettings> channels) {
        return new Settings(serverName, proxyEnabled, cooldownMillis, antiRepeatWindowMillis,
                antiRepeatSimilarity, maxMessageLength, defaultChannel, privateChannel,
                globalPrefix, prefixChannel, filters, channels, privateSenderFormat,
                privateReceiverFormat, privateSpyFormat, privateCommands, language, debug, shadowMute);
    }

    public ChannelSettings channel(String id) {
        if (id == null) {
            return null;
        }
        return channels.get(id.toLowerCase(Locale.ROOT));
    }

    public String resolveChannel(String input) {
        if (input == null) {
            return null;
        }
        String normalized = input.toLowerCase(Locale.ROOT);
        ChannelSettings direct = channels.get(normalized);
        if (direct != null) {
            return direct.id();
        }
        for (ChannelSettings channel : channels.values()) {
            if (channel.aliases().stream().anyMatch(alias -> alias.equalsIgnoreCase(normalized))) {
                return channel.id();
            }
        }
        return null;
    }

    public record ChannelSettings(
            String id,
            String permission,
            double range,
            boolean crossServer,
            List<String> aliases,
            String format,
            String globalPrefix,
            String prefixChannel,
            List<FormatRule> dynamicFormats
    ) {
        public ChannelSettings {
            aliases = List.copyOf(aliases);
            dynamicFormats = List.copyOf(dynamicFormats);
        }
    }

    /**
     * Conditional formatting for a channel. A rule matches when every condition it
     * declares is satisfied (world AND permission); an empty condition list matches
     * anything. When a rule matches, {@code format} replaces the channel format if
     * set, otherwise {@code prefix} and {@code suffix} wrap the channel format.
     */
    public record FormatRule(
            List<String> worlds,
            List<String> permissions,
            String format,
            String prefix,
            String suffix
    ) {
        public FormatRule {
            worlds = List.copyOf(worlds);
            permissions = List.copyOf(permissions);
            format = format == null ? "" : format;
            prefix = prefix == null ? "" : prefix;
            suffix = suffix == null ? "" : suffix;
        }
    }

    public record FilterRule(Pattern pattern, String replacement) {
        public String replacementFor(String matchedText) {
            return replacement.codePointCount(0, replacement.length()) == 1
                    ? replacement.repeat(matchedText.codePointCount(0, matchedText.length()))
                    : replacement;
        }
    }

    public record PrivateCommandSettings(CommandSettings message, CommandSettings reply) {
    }

    public record CommandSettings(String name, List<String> aliases, String usage) {
        public CommandSettings {
            name = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
            aliases = List.copyOf(aliases == null ? List.of() : aliases);
            usage = usage == null ? "" : usage;
        }
    }
}
