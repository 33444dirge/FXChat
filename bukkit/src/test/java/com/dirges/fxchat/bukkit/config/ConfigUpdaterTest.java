package com.dirges.fxchat.bukkit.config;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConfigUpdaterTest {
    @TempDir Path directory;

    private boolean update(Path file, String defaults) throws Exception {
        return ConfigUpdater.update(file.toFile(), "config.yml",
                ignored -> new ByteArrayInputStream(defaults.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void addsNestedKeysAndSectionsWithoutReplacingUserValues() throws Exception {
        Path file = directory.resolve("config.yml");
        Files.writeString(file, """
                # 用户注释
                chat:
                  cooldown: 0
                  enabled: false
                  format: ''
                  aliases: []
                custom: 保留
                """);
        String defaults = """
                chat:
                  cooldown: 750
                  enabled: true
                  format: default
                  aliases: [g]
                  # 新增键
                  max-length: 256
                new-section:
                  nested:
                    value: 新值
                """;
        assertTrue(update(file, defaults));
        YamlConfiguration result = YamlConfiguration.loadConfiguration(file.toFile());
        assertEquals(0, result.getInt("chat.cooldown"));
        assertFalse(result.getBoolean("chat.enabled"));
        assertEquals("", result.getString("chat.format"));
        assertEquals(List.of(), result.getStringList("chat.aliases"));
        assertEquals("保留", result.getString("custom"));
        assertEquals(256, result.getInt("chat.max-length"));
        assertEquals("新值", result.getString("new-section.nested.value"));
        assertTrue(Files.readString(file).contains("用户注释"));
        assertTrue(Files.readString(file).contains("新增键"));
        String saved = Files.readString(file);
        assertFalse(update(file, defaults));
        assertEquals(saved, Files.readString(file));
    }

    @Test
    void preservesAlternativeValueTypesAndWholeLists() throws Exception {
        Path file = directory.resolve("lang.yml");
        String original = "message: custom text\nactions: []\n";
        Files.writeString(file, original);
        assertFalse(update(file, "message:\n  text: default\nactions:\n  - text: default\n"));
        assertEquals(original, Files.readString(file));
    }

    @Test
    void invalidYamlIsNeverOverwritten() throws Exception {
        Path file = directory.resolve("config.yml");
        String invalid = "chat: [broken\n";
        Files.writeString(file, invalid);
        assertThrows(InvalidConfigurationException.class, () -> update(file, "language: zh_CN\n"));
        assertEquals(invalid, Files.readString(file));
    }

    @Test
    void createsMissingFileAndParentDirectory() throws Exception {
        Path file = directory.resolve("nested/config.yml");
        assertTrue(update(file, "language: zh_CN\n"));
        assertEquals("zh_CN", YamlConfiguration.loadConfiguration(file.toFile()).getString("language"));
    }
}
