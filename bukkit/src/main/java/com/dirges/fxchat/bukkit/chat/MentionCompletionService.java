package com.dirges.fxchat.bukkit.chat;

import com.dirges.fxchat.bukkit.config.FunctionSettings;
import com.dirges.fxchat.bukkit.player.PlayerSessionManager;
import com.dirges.fxchat.bukkit.scheduler.SchedulerFacade;
import org.bukkit.entity.Player;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Keeps FXChat's @-mentions in the client's custom chat completion list. */
public final class MentionCompletionService implements AutoCloseable {
    private final SchedulerFacade scheduler;
    private final PlayerSessionManager sessions;
    private final Object lock = new Object();
    private final Map<UUID, Viewer> advertised = new HashMap<>();
    private volatile Set<String> candidates = Set.of();
    private volatile FunctionSettings settings;
    private volatile boolean closed;

    public MentionCompletionService(
            SchedulerFacade scheduler,
            PlayerSessionManager sessions,
            FunctionSettings settings
    ) {
        this.scheduler = scheduler;
        this.sessions = sessions;
        this.settings = settings;
    }

    public void updateSettings(FunctionSettings settings) {
        this.settings = settings;
        refresh();
    }

    public void refresh() {
        refreshFor(null);
    }

    public void refreshFor(UUID initializingPlayerId) {
        List<UUID> recipients;
        synchronized (lock) {
            if (closed) {
                return;
            }
            Set<String> next = new LinkedHashSet<>();
            FunctionSettings current = settings;
            if (current.mention().enabled()) {
                sessions.onlineNameIndex().values().stream()
                        .filter(target -> sessions.isMentionable(target.id()))
                        .map(PlayerSessionManager.OnlinePlayer::name)
                        .filter(name -> !name.isBlank())
                        .map(name -> "@" + name)
                        .forEach(next::add);
            }
            if (current.mentionAll().enabled()) {
                current.mentionAll().keys().stream().filter(key -> !key.isBlank()).forEach(next::add);
            }
            if (next.equals(candidates)) {
                recipients = initializingPlayerId == null ? List.of() : List.of(initializingPlayerId);
            } else {
                candidates = Set.copyOf(next);
                recipients = sessions.onlineIds();
            }
        }
        for (UUID playerId : recipients) {
            sessions.runAt(playerId, scheduler, this::sendCompletions);
        }
    }

    private void sendCompletions(Player player) {
        if (closed || !player.isOnline()) {
            return;
        }
        UUID id = player.getUniqueId();
        Viewer viewer;
        synchronized (lock) {
            if (closed || !sessions.isCurrent(player)) {
                return;
            }
            viewer = advertised.get(id);
            if (viewer == null || viewer.player.get() != player) {
                viewer = new Viewer(player);
                advertised.put(id, viewer);
            }
        }
        // Serialize packet submission with withdrawal for this connection only.
        synchronized (viewer) {
            if (!closed) {
                viewer.update(player, candidates);
            }
        }
    }

    public void forget(UUID playerId) {
        synchronized (lock) {
            advertised.remove(playerId);
        }
    }

    @Override
    public void close() {
        List<Viewer> viewers;
        synchronized (lock) {
            closed = true;
            candidates = Set.of();
            viewers = List.copyOf(advertised.values());
            advertised.clear();
        }
        // Disabled plugins cannot schedule new entity tasks. On Shiroha this API
        // only enqueues a REMOVE packet. Never replace the client's entire list.
        for (Viewer viewer : viewers) {
            synchronized (viewer) {
                Player player = viewer.player.get();
                if (player == null) {
                    continue;
                }
                try {
                    viewer.update(player, Set.of());
                } catch (RuntimeException failure) {
                    // A failed connection must not interrupt the rest of onDisable.
                    System.getLogger("FXChat").log(System.Logger.Level.WARNING,
                            "Could not withdraw chat completions for " + viewer.name, failure);
                }
            }
        }
    }

    private static final class Viewer {
        private final WeakReference<Player> player;
        private final String name;
        private Set<String> sent = Set.of();

        private Viewer(Player player) {
            this.player = new WeakReference<>(player);
            this.name = player.getName();
        }

        private void update(Player recipient, Set<String> next) {
            if (next.equals(sent)) {
                return;
            }
            List<String> removed = difference(sent, next);
            List<String> added = difference(next, sent);
            if (!removed.isEmpty()) {
                recipient.removeCustomChatCompletions(removed);
            }
            if (!added.isEmpty()) {
                recipient.addCustomChatCompletions(added);
            }
            sent = next;
        }

        // Keep one shared candidate snapshot, excluding self only on the wire.
        private List<String> difference(Set<String> left, Set<String> right) {
            String self = "@" + name;
            List<String> result = new ArrayList<>();
            for (String value : left) {
                if (!value.equals(self) && !right.contains(value)) {
                    result.add(value);
                }
            }
            return result;
        }
    }
}
