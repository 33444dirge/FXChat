package com.dirges.fxchat.bukkit.render;

import com.dirges.fxchat.bukkit.text.MessageColorParser;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class FormatConditions {
    private static final Pattern TAG = Pattern.compile("(?<!\\\\)<(?:(/if-not-empty)|if-not-empty(?::([^<>]*))?)>");
    private static final String VARIABLE = "%[^%<>\\s]+%";
    private static final Pattern VARIABLES = Pattern.compile(VARIABLE + "(?:," + VARIABLE + ")*");
    private static final Pattern CONDITION_VARIABLE = Pattern.compile(VARIABLE);
    private static final Pattern PLACEHOLDER = Pattern.compile("%[^%]+%");

    private FormatConditions() {
    }

    static String expand(String template, Function<String, String> placeholders, Runnable warnMalformed) {
        Matcher matcher = TAG.matcher(template);
        if (!matcher.find()) {
            return placeholders.apply(template);
        }

        StringBuilder selected = new StringBuilder(template.length());
        Map<String, String> resolved = new HashMap<>();
        String variable = null;
        boolean malformed = false;
        int offset = 0;
        do {
            if (matcher.group(1) == null) {
                malformed |= variable != null;
                selected.append(template, offset, matcher.start());
                variable = matcher.group(2) == null ? "" : matcher.group(2);
            } else {
                if (variable == null || !VARIABLES.matcher(variable).matches()) {
                    malformed = true;
                    selected.append(template, offset, matcher.start());
                } else if (allPresent(variable, placeholders, resolved)) {
                    selected.append(template, offset, matcher.start());
                }
                variable = null;
            }
            offset = matcher.end();
        } while (matcher.find());
        selected.append(template, offset, template.length());
        if (malformed || variable != null) {
            warnMalformed.run();
        }
        return expandSelected(selected.toString(), placeholders, resolved);
    }

    private static boolean allPresent(String variables, Function<String, String> placeholders,
                                      Map<String, String> resolved) {
        Matcher matcher = CONDITION_VARIABLE.matcher(variables);
        while (matcher.find()) {
            if (resolved.computeIfAbsent(matcher.group(), key -> resolve(key, placeholders)).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static String resolve(String variable, Function<String, String> placeholders) {
        try {
            String value = placeholders.apply(variable);
            if (value == null || value.isBlank() || value.equals(variable)) {
                return "";
            }
            String visible = PlainTextComponentSerializer.plainText()
                    .serialize(MiniMessage.miniMessage().deserialize(MessageColorParser.convert(value)));
            if (visible.codePoints().allMatch(character -> Character.isWhitespace(character)
                    || Character.isSpaceChar(character)) || visible.strip().equals(variable)) {
                return "";
            }
            return value;
        } catch (RuntimeException | LinkageError exception) {
            return "";
        }
    }

    private static String expandSelected(String selected, Function<String, String> placeholders,
                                         Map<String, String> resolved) {
        if (resolved.isEmpty()) {
            return placeholders.apply(selected);
        }
        // Expand surrounding placeholders separately so a resolved value is inserted exactly once.
        StringBuilder result = new StringBuilder(selected.length());
        Matcher matcher = PLACEHOLDER.matcher(selected);
        int offset = 0;
        while (matcher.find()) {
            String value = resolved.get(matcher.group());
            if (value == null) {
                continue;
            }
            result.append(placeholders.apply(selected.substring(offset, matcher.start())));
            result.append(value);
            offset = matcher.end();
        }
        return result.append(placeholders.apply(selected.substring(offset))).toString();
    }
}
