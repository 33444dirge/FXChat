package com.dirges.fxchat.bukkit.chat;

import com.dirges.fxchat.bukkit.config.Settings;
import com.dirges.fxchat.bukkit.scheduler.SchedulerFacade;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Collection;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Applies local filters immediately and refreshes TrChat-compatible cloud word lists off-thread. */
public final class ChatFilterService implements AutoCloseable {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final SchedulerFacade scheduler;
    private final File file;
    private final Consumer<String> warning;
    private final AtomicReference<Rules> rules = new AtomicReference<>(Rules.DISABLED);
    private final Object cacheWrites = new Object();

    public record Check(boolean matched, boolean selfOnly, String filtered) { }

    private record CloudSource(List<String> urls, List<String> ignored, String replacement) { }
    private record Rules(Targets targets, boolean selfOnly, List<Settings.FilterRule> local,
                         CloudSource source, List<Settings.FilterRule> cloud) {
        static final Rules DISABLED = new Rules(Targets.DISABLED, false, List.of(), null, List.of());

        Rules withCloud(List<Settings.FilterRule> updated) {
            return new Rules(targets, selfOnly, local, source, updated);
        }
    }

    public ChatFilterService(SchedulerFacade scheduler, File file, Consumer<String> warning) {
        this.scheduler = scheduler;
        this.file = file;
        this.warning = warning;
    }

    public void update(List<Settings.FilterRule> localRules) {
        update(localRules, YamlConfiguration.loadConfiguration(file));
    }

    public void update(List<Settings.FilterRule> localRules, FileConfiguration config) {
        String action = config.getString("chat-action", "replace").trim();
        boolean selfOnly = "self-only".equalsIgnoreCase(action);
        if (!selfOnly && !"replace".equalsIgnoreCase(action)) {
            warning.accept("Invalid filters.yml chat-action '" + action + "', using replace.");
        }
        boolean enabled = config.getBoolean("enabled", false);
        Targets targets = enabled ? new Targets(
                config.getBoolean("targets.chat", true),
                config.getBoolean("targets.sign.enabled", config.getBoolean("targets.sign", true)),
                config.getBoolean("targets.anvil.enabled", config.getBoolean("targets.anvil", true)),
                config.getString("targets.sign.replacement", config.getString("replacement", "*")),
                config.getString("targets.anvil.replacement", config.getString("replacement", "*"))
        ) : Targets.DISABLED;
        CloudSource source = enabled && config.getBoolean("cloud.enabled", false)
                ? new CloudSource(List.copyOf(config.getStringList("cloud.urls")),
                List.copyOf(config.getStringList("cloud.ignored")), config.getString("replacement", "***")) : null;
        Rules previous = rules.get();
        Rules next = new Rules(targets, selfOnly && targets.chat(), List.copyOf(localRules), source,
                source != null && source.equals(previous.source()) ? previous.cloud() : List.of());
        rules.set(next);
        if (source != null) scheduler.runAsync(() -> refresh(next));
    }

    public String filterChat(String message) {
        return filterChatPreservingMatches(message, List.of(), List.of());
    }

    public String filterChatPreservingPlayerNames(String message, Collection<String> playerNames) {
        return filterChatPreservingMatches(message, playerNames, List.of());
    }

    public String filterChatPreservingMatches(
            String message, Collection<String> playerNames, Collection<Pattern> protectedPatterns
    ) {
        return checkChat(message, playerNames, protectedPatterns).filtered();
    }

    public Check checkChat(String message, Collection<String> playerNames, Collection<Pattern> protectedPatterns) {
        Rules current = rules.get();
        if (!current.targets().chat() || message == null || message.isEmpty()) {
            return new Check(false, false, message);
        }
        List<Range> ranges = new ArrayList<>();
        String names = (playerNames == null ? List.<String>of() : playerNames).stream()
                .filter(name -> name != null && !name.isBlank())
                .sorted(Comparator.comparingInt(String::length).reversed())
                .map(Pattern::quote)
                .collect(java.util.stream.Collectors.joining("|"));
        if (!names.isBlank()) {
            Matcher namesMatcher = Pattern.compile("(?<![A-Za-z0-9_])(?:" + names + ")(?![A-Za-z0-9_])",
                    Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(message);
            while (namesMatcher.find()) ranges.add(new Range(namesMatcher.start(), namesMatcher.end()));
        }
        if (protectedPatterns != null) for (Pattern pattern : protectedPatterns) {
            Matcher matcher = pattern.matcher(message);
            while (matcher.find()) ranges.add(new Range(matcher.start(), matcher.end()));
        }
        if (ranges.isEmpty()) return filter(current, message, null);
        ranges.sort(Comparator.comparingInt(Range::start));
        StringBuilder result = new StringBuilder(message.length());
        int end = 0;
        boolean matched = false;
        for (Range range : ranges) {
            if (range.end() <= end) continue;
            int start = Math.max(end, range.start());
            if (start > end) {
                Check part = filter(current, message.substring(end, start), null);
                result.append(part.filtered());
                matched |= part.matched();
            }
            result.append(message, start, range.end());
            end = range.end();
        }
        if (end < message.length()) {
            Check part = filter(current, message.substring(end), null);
            result.append(part.filtered());
            matched |= part.matched();
        }
        return new Check(matched, matched && current.selfOnly(), result.toString());
    }

    public String filterSign(String message) {
        Rules current = rules.get();
        return current.targets().sign() ? filter(current, message, current.targets().signReplacement()).filtered() : message;
    }

    public String filterAnvil(String message) {
        Rules current = rules.get();
        return current.targets().anvil() ? filter(current, message, current.targets().anvilReplacement()).filtered() : message;
    }

    private static Check filter(Rules current, String message, String replacement) {
        Check local = apply(message, current.local(), replacement);
        Check cloud = apply(local.filtered(), current.cloud(), replacement);
        boolean matched = local.matched() || cloud.matched();
        return new Check(matched, matched && current.selfOnly(), cloud.filtered());
    }

    private void refresh(Rules expected) {
        CloudSource source = expected.source();
        List<String> words = new ArrayList<>();
        // Warm the first snapshot from disk before waiting for network timeouts.
        if (expected.cloud().isEmpty()) {
            for (String url : source.urls()) {
                File cache = cacheFile(url);
                if (!cache.isFile()) continue;
                try {
                    words.addAll(parseWords(Files.readString(cache.toPath()), source.ignored()));
                } catch (Exception failure) {
                    warning.accept("Could not load cached chat filter: " + failure.getMessage());
                }
            }
            Rules warm = expected.withCloud(compile(words, source.replacement()));
            if (!rules.compareAndSet(expected, warm)) return;
            expected = warm;
            words.clear();
        }
        for (String url : source.urls()) {
            if (rules.get() != expected) return;
            try {
                words.addAll(readWords(url, source.ignored(), expected));
            } catch (Exception exception) {
                warning.accept("Could not refresh cloud chat filter " + url + ": " + exception.getMessage());
            }
        }
        rules.compareAndSet(expected, expected.withCloud(compile(words, source.replacement())));
    }

    private File cacheFile(String url) {
        return new File(new File(file.getParentFile(), "filter-cache"), cacheName(url));
    }

    private List<String> readWords(String url, List<String> ignored, Rules expected) throws Exception {
        File cache = cacheFile(url);
        Exception failure = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (rules.get() != expected) return List.of();
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .header("Accept", "application/json")
                        .header("User-Agent", "FXChat cloud-filter")
                        .timeout(Duration.ofSeconds(60)).GET().build();
                HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new IllegalStateException("HTTP " + response.statusCode());
                }
                List<String> words = parseWords(response.body(), ignored);
                synchronized (cacheWrites) {
                    if (rules.get() != expected) return List.of();
                    Files.createDirectories(cache.toPath().getParent());
                    Files.writeString(cache.toPath(), response.body(), StandardCharsets.UTF_8);
                }
                return words;
            } catch (Exception exception) {
                failure = exception;
            }
        }
        if (cache.isFile()) {
            return parseWords(Files.readString(cache.toPath(), StandardCharsets.UTF_8), ignored);
        }
        throw failure == null ? new IllegalStateException("No response") : failure;
    }

    private static List<String> parseWords(String body, List<String> ignored) {
        JsonObject database = JsonParser.parseString(body).getAsJsonObject();
        if (!database.has("words") || !database.get("words").isJsonArray()) {
            throw new IllegalArgumentException("missing words array");
        }
        List<String> words = new ArrayList<>();
        for (JsonElement entry : database.getAsJsonArray("words")) {
            String word = entry.getAsString();
            if (!word.isBlank() && ignored.stream().noneMatch(value -> value.equalsIgnoreCase(word))) {
                words.add(word);
            }
        }
        return words;
    }

    private static String cacheName(String url) {
        return Integer.toUnsignedString(url.hashCode(), 16) + ".json";
    }

    private static List<Settings.FilterRule> compile(List<String> words, String replacement) {
        List<Settings.FilterRule> rules = new ArrayList<>();
        for (String word : words) {
            try {
                rules.add(new Settings.FilterRule(Pattern.compile(Pattern.quote(word), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE),
                        replacement));
            } catch (RuntimeException ignored) {
                // A malformed remote entry must not discard the rest of the dictionary.
            }
        }
        return List.copyOf(rules);
    }

    private static Check apply(String message, List<Settings.FilterRule> rules, String replacementOverride) {
        String result = message;
        boolean matched = false;
        for (Settings.FilterRule rule : rules) {
            Matcher matcher = rule.pattern().matcher(result);
            if (!matcher.find()) continue;
            matched = true;
            StringBuilder replacement = new StringBuilder(result.length());
            Settings.FilterRule effective = replacementOverride == null
                    ? rule : new Settings.FilterRule(rule.pattern(), replacementOverride);
            do {
                matcher.appendReplacement(replacement, Matcher.quoteReplacement(effective.replacementFor(matcher.group())));
            } while (matcher.find());
            matcher.appendTail(replacement);
            result = replacement.toString();
        }
        return new Check(matched, false, result);
    }

    @Override
    public void close() {
        rules.set(Rules.DISABLED);
    }

    private record Targets(boolean chat, boolean sign, boolean anvil, String signReplacement, String anvilReplacement) {
        private static final Targets DISABLED = new Targets(false, false, false, "*", "*");
    }

    private record Range(int start, int end) { }
}
