package com.dirges.fxchat.bukkit.hook;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Level;

/** Binds to the installed SuperVanish API, including Folia builds of the plugin. */
public final class SuperVanishHook implements Listener, AutoCloseable {
    private static final String PLUGIN_NAME = "SuperVanish";
    private static final String API_PACKAGE = "de.myzelyam.api.vanish.";

    private final Plugin owner;
    private final Consumer<Player> stateChanged;
    private final Runnable resample;
    private final Listener vanishEvents = new Listener() { };
    private volatile Predicate<Player> mentionable = player -> true;

    public SuperVanishHook(Plugin owner, Consumer<Player> stateChanged, Runnable resample) {
        this.owner = owner;
        this.stateChanged = stateChanged;
        this.resample = resample;
        PluginManager manager = owner.getServer().getPluginManager();
        Plugin provider = manager.getPlugin(PLUGIN_NAME);
        if (provider != null) {
            bind(provider);
        }
        manager.registerEvents(this, owner);
    }

    public boolean isMentionable(Player player) {
        return mentionable.test(player);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEnable(PluginEnableEvent event) {
        if (PLUGIN_NAME.equals(event.getPlugin().getName())) {
            bind(event.getPlugin());
            resample.run();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDisable(PluginDisableEvent event) {
        if (PLUGIN_NAME.equals(event.getPlugin().getName())) {
            suspend();
            resample.run();
        }
    }

    private void bind(Plugin provider) {
        suspend();
        if (!provider.isEnabled()) {
            return;
        }
        try {
            ClassLoader loader = provider.getClass().getClassLoader();
            Method isInvisible = loader.loadClass(API_PACKAGE + "VanishAPI").getMethod("isInvisible", Player.class);
            PluginManager manager = owner.getServer().getPluginManager();
            for (String eventName : new String[] {"PostPlayerHideEvent", "PostPlayerShowEvent"}) {
                Class<? extends PlayerEvent> type = loader.loadClass(API_PACKAGE + eventName)
                        .asSubclass(PlayerEvent.class);
                manager.registerEvent(type, vanishEvents, EventPriority.MONITOR, (listener, event) ->
                        stateChanged.accept(((PlayerEvent) event).getPlayer()), owner);
            }
            AtomicBoolean warned = new AtomicBoolean();
            mentionable = player -> {
                try {
                    return Boolean.FALSE.equals(isInvisible.invoke(null, player));
                } catch (ReflectiveOperationException | LinkageError exception) {
                    if (warned.compareAndSet(false, true)) {
                        owner.getLogger().log(Level.WARNING, "Could not read SuperVanish status", exception);
                    }
                    return false;
                }
            };
        } catch (ReflectiveOperationException | LinkageError | RuntimeException exception) {
            suspend();
            owner.getLogger().log(Level.WARNING, "SuperVanish is installed but its mention hook is unavailable", exception);
        }
    }

    private void suspend() {
        // Known installations with unavailable state must not advertise unverified players.
        mentionable = player -> false;
        HandlerList.unregisterAll(vanishEvents);
    }

    @Override
    public void close() {
        suspend();
        HandlerList.unregisterAll(this);
    }
}
