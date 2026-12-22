package com.dirges.fxchat.bukkit.command;

import org.bukkit.command.Command;
import org.bukkit.command.FormattedCommandAlias;
import org.bukkit.command.PluginCommand;
import org.bukkit.help.GenericCommandHelpTopic;
import org.bukkit.help.HelpMap;
import org.bukkit.help.HelpTopic;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Keeps Bukkit's shared help topics from owning retired FXChat command instances. */
public final class ConfiguredCommandHelp {
    private static final String RETIRED_PREFIX = "fxchat:retired-help:";

    private final HelpMap help;
    private final Consumer<String> warning;
    private final Field commandField;

    public ConfiguredCommandHelp(HelpMap help, Consumer<String> warning) {
        this.help = help;
        this.warning = warning;
        Field field = null;
        try {
            Field candidate = GenericCommandHelpTopic.class.getDeclaredField("command");
            if (candidate.getType() == Command.class && candidate.trySetAccessible()) {
                field = candidate;
            }
        } catch (ReflectiveOperationException | RuntimeException exception) {
            warning.accept("Could not access Bukkit command help entries: " + exception.getMessage());
        }
        commandField = field;
    }

    public void detach(List<ConfigCommand> commands) {
        replaceLinks(command -> commands.contains(command) ? retired(command) : command);
    }

    public void detachDeclared(Plugin owner) {
        replaceLinks(command -> command instanceof PluginCommand declared && declared.getPlugin() == owner
                ? retired(command) : command);
    }

    private static Command retired(Command command) {
        // This unregistered Bukkit object preserves topic metadata without holding FXChat classes.
        var placeholder = new FormattedCommandAlias(RETIRED_PREFIX + command.getLabel(), new String[0]);
        placeholder.setPermission(command.getPermission());
        return placeholder;
    }

    public void attach(List<? extends Command> commands, Plugin owner) {
        Map<String, Command> replacements = new HashMap<>();
        for (Command command : commands) {
            replacements.put(RETIRED_PREFIX + command.getLabel(), command);
        }
        replaceLinks(command -> {
            if (command instanceof FormattedCommandAlias) {
                return replacements.getOrDefault(command.getName(), command);
            }
            if (!command.isRegistered() && command.getClass().getName().equals(ConfigCommand.class.getName())) {
                return replacements.getOrDefault(RETIRED_PREFIX + command.getLabel(), command);
            }
            if (command instanceof PluginCommand declared && !declared.getPlugin().isEnabled()
                    && declared.getPlugin().getName().equals(owner.getName())) {
                return replacements.getOrDefault(RETIRED_PREFIX + command.getLabel(), command);
            }
            return command;
        });
    }

    private void replaceLinks(java.util.function.UnaryOperator<Command> replacement) {
        if (commandField == null) {
            return;
        }
        try {
            for (HelpTopic topic : help.getHelpTopics()) {
                if (topic instanceof GenericCommandHelpTopic) {
                    Command current = (Command) commandField.get(topic);
                    Command next = replacement.apply(current);
                    if (current != next) {
                        commandField.set(topic, next);
                    }
                }
            }
        } catch (IllegalAccessException | RuntimeException exception) {
            warning.accept("Could not update Bukkit command help entries: " + exception.getMessage());
        }
    }
}
