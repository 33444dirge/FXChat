package com.dirges.fxchat.bukkit.chat;

import com.dirges.fxchat.bukkit.config.Settings;
import com.dirges.fxchat.bukkit.scheduler.SchedulerFacade;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatFilterServiceTest {
    @TempDir Path folder;
    private final List<String> warnings = new ArrayList<>();
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    private final Settings.FilterRule local = new Settings.FilterRule(Pattern.compile("word", Pattern.CASE_INSENSITIVE), "*");
    private final YamlConfiguration config = new YamlConfiguration();

    private ChatFilterService create() {
        var scheduler = mock(SchedulerFacade.class);
        doAnswer(call -> tasks.add(call.getArgument(0))).when(scheduler).runAsync(any());
        config.set("enabled", true);
        config.set("chat-action", "self-only");
        config.set("replacement", "*");
        return new ChatFilterService(scheduler, folder.resolve("filters.yml").toFile(), warnings::add);
    }

    private ChatFilterService.Check check(ChatFilterService service, String body) {
        return service.checkChat(body, List.of("WordUser"), List.of(Pattern.compile("\\[word]")));
    }

    @Test void matchingUsesRealHitsAndPreservesProtectedRanges() {
        var service = create();
        service.update(List.of(local, new Settings.FilterRule(Pattern.compile("\\*\\*"), "*")), config);
        assertFalse(check(service, "WordUser [word] *").matched());
        var hit = check(service, "WordUser WoRd [word] word!");
        assertEquals("WordUser **** [word] ****!", hit.filtered());
        assertTrue(hit.selfOnly());
        assertTrue(check(service, "**").selfOnly());
        assertTrue(check(service, "WordUserSuffix").selfOnly());
        assertEquals("****", service.filterChat("word"));
        assertEquals("****", service.filterSign("word"));
        assertEquals("****", service.filterAnvil("word"));
    }

    @Test void oldUnknownAndDisabledModesRemainCompatible() {
        var service = create();
        config.set("chat-action", null);
        service.update(List.of(local), config);
        assertEquals(new ChatFilterService.Check(true, false, "****"), check(service, "word"));
        config.set("chat-action", "typo");
        service.update(List.of(local), config);
        assertFalse(check(service, "word").selfOnly());
        assertEquals(1, warnings.size());
        config.set("chat-action", "self-only");
        config.set("targets.chat", false);
        service.update(List.of(local), config);
        assertFalse(check(service, "word").matched());
        assertEquals("****", service.filterSign("word"));
        config.set("enabled", false);
        config.set("targets.chat", true);
        service.update(List.of(local), config);
        assertFalse(check(service, "word").matched());
        assertEquals("word", service.filterSign("word"));
    }

    @Test void cloudDownloadCacheAndIgnoredWordsUseSameDecision() throws Exception {
        var service = create();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", exchange -> {
            byte[] body = "{\"words\":[\"cloudwordX\",\"skipme\"]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var stream = exchange.getResponseBody()) { stream.write(body); }
        });
        http.start();
        try {
            config.set("cloud.enabled", true);
            config.set("cloud.urls", List.of("http://127.0.0.1:" + http.getAddress().getPort() + "/"));
            config.set("cloud.ignored", List.of("SKIPME"));
            service.update(List.of(), config);
            assertFalse(check(service, "cloudwordX").matched());
            tasks.remove().run();
            assertTrue(check(service, "cloudwordX").selfOnly());
            assertFalse(check(service, "skipme").matched());
        } finally {
            http.stop(0);
        }
        var offline = create();
        offline.update(List.of(), config);
        tasks.remove().run();
        assertTrue(check(offline, "cloudwordX").selfOnly());
        assertTrue(warnings.isEmpty());
    }

    @Test void failedCloudWithoutCacheKeepsLocalAndStaleTasksCannotReplaceReloadOrClose() throws Exception {
        var service = create();
        config.set("cloud.enabled", true);
        String url = "invalid-url";
        config.set("cloud.urls", List.of(url));
        service.update(List.of(local), config);
        tasks.remove().run();
        assertTrue(check(service, "word").selfOnly());
        assertEquals(1, warnings.size());
        Path cache = Files.createDirectory(folder.resolve("filter-cache"));
        Files.writeString(cache.resolve(Integer.toUnsignedString(url.hashCode(), 16) + ".json"), "{\"words\":[\"stale\"]}");
        service.update(List.of(local), config);
        config.set("cloud.enabled", false);
        service.update(List.of(local), config);
        tasks.remove().run();
        assertFalse(check(service, "stale").matched());
        config.set("cloud.enabled", true);
        service.update(List.of(local), config);
        service.close();
        tasks.remove().run();
        assertFalse(check(service, "word stale").matched());
    }
}
