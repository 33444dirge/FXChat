package com.dirges.fxchat.bukkit.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.Function;

/** Adds bundled configuration keys without replacing user values or list entries. */
public final class ConfigUpdater {
    private ConfigUpdater() {
    }

    public static boolean update(File file, String resource, Function<String, InputStream> resources)
            throws IOException, org.bukkit.configuration.InvalidConfigurationException {
        YamlConfiguration current = new YamlConfiguration();
        current.options().parseComments(true);
        if (file.exists()) {
            // Unlike loadConfiguration, load throws on invalid YAML; never overwrite a broken file.
            current.load(file);
        }
        YamlConfiguration defaults = new YamlConfiguration();
        defaults.options().parseComments(true);
        try (InputStream stream = resources.apply(resource)) {
            if (stream == null) {
                throw new IOException("Missing bundled configuration: " + resource);
            }
            defaults.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        if (!merge(current, defaults)) {
            return false;
        }
        Path target = file.toPath().toAbsolutePath();
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), ".fxchat-config-", ".tmp");
        try {
            current.save(temporary.toFile());
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        return true;
    }

    private static boolean merge(ConfigurationSection current, ConfigurationSection defaults) {
        boolean changed = false;
        for (String key : defaults.getKeys(false)) {
            if (!current.contains(key, true)) {
                ConfigurationSection section = defaults.getConfigurationSection(key);
                if (section == null) {
                    current.set(key, defaults.get(key));
                } else {
                    merge(current.createSection(key), section);
                }
                current.setComments(key, defaults.getComments(key));
                current.setInlineComments(key, defaults.getInlineComments(key));
                changed = true;
            } else if (current.isConfigurationSection(key) && defaults.isConfigurationSection(key)) {
                changed |= merge(current.getConfigurationSection(key), defaults.getConfigurationSection(key));
            }
        }
        return changed;
    }
}
