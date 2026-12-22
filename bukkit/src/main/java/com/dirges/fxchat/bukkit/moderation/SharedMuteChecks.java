package com.dirges.fxchat.bukkit.moderation;

import com.dirges.fxchat.bukkit.moderation.MuteService.PersonalMute;
import com.dirges.fxchat.bukkit.scheduler.SchedulerFacade;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Shared MySQL is authoritative. Only online sessions have state. */
final class SharedMuteChecks implements AutoCloseable {
    private static final int BATCH_SIZE = 128;

    @FunctionalInterface
    interface Connections {
        Connection open() throws SQLException;
    }

    private final SchedulerFacade scheduler;
    private final Connections connections;
    private final Consumer<String> warning;
    private final Map<UUID, PersonalMute> sessions = new HashMap<>();
    private final LinkedHashMap<UUID, Object> pending = new LinkedHashMap<>();
    private final Set<UUID> invalidRows = new HashSet<>();
    private boolean started;
    private boolean running;
    private boolean closed;
    private long retryAfter;

    SharedMuteChecks(SchedulerFacade scheduler, Connections connections, Consumer<String> warning) {
        this.scheduler = scheduler;
        this.connections = connections;
        this.warning = warning;
    }

    synchronized void start() {
        started = true;
        pump();
    }

    synchronized void join(UUID id) {
        if (closed) return;
        sessions.put(id, PersonalMute.PENDING);
        pending.put(id, new Object());
        pump();
    }

    synchronized void quit(UUID id) {
        pending.remove(id);
        sessions.remove(id);
        invalidRows.remove(id);
    }

    synchronized void changed(UUID id) {
        if (sessions.containsKey(id)) join(id);
    }

    synchronized void refreshAll() {
        if (closed) return;
        sessions.replaceAll((id, state) -> {
            pending.put(id, new Object());
            return PersonalMute.PENDING;
        });
        pump();
    }

    synchronized void pollOnline() {
        // An empty origin cannot send a plugin message. Keep confirmed states usable
        // during background reads, without replacing a join or notification token.
        if (!started || closed || sessions.isEmpty() || System.currentTimeMillis() < retryAfter) return;
        Object token = new Object();
        for (UUID id : sessions.keySet()) pending.putIfAbsent(id, token);
        pump();
    }

    synchronized PersonalMute personal(UUID id) {
        PersonalMute state = sessions.getOrDefault(id, PersonalMute.PENDING);
        MuteRecord record = state.record();
        if (record != null && record.activeAt(System.currentTimeMillis())) {
            sessions.put(id, PersonalMute.CLEAR);
            return PersonalMute.CLEAR;
        }
        return state;
    }

    // A burst of joins shares one asynchronous reader. Never hold this monitor during JDBC.
    private synchronized void pump() {
        if (!started || closed || running || pending.isEmpty() || System.currentTimeMillis() < retryAfter) return;
        running = true;
        scheduler.runAsync(this::drain);
    }

    private void drain() {
        try (Connection connection = connections.open()) {
            while (true) {
                Map<UUID, Object> batch = new LinkedHashMap<>();
                synchronized (this) {
                    if (closed || pending.isEmpty()) return;
                    for (var entry : pending.entrySet()) {
                        batch.put(entry.getKey(), entry.getValue());
                        if (batch.size() == BATCH_SIZE) break;
                    }
                }
                Map<UUID, PersonalMute> results = readBatch(connection, batch.keySet());
                synchronized (this) {
                    batch.forEach((id, token) -> {
                        // A newer notification, reload, quit or rejoin invalidates just this player.
                        if (!pending.remove(id, token)) return;
                        PersonalMute state = results.getOrDefault(id, PersonalMute.CLEAR);
                        if (!state.pending()) invalidRows.remove(id);
                        sessions.put(id, state);
                    });
                }
            }
        } catch (SQLException | RuntimeException failure) {
            synchronized (this) {
                if (closed) return;
                retryAfter = System.currentTimeMillis() + 5000L;
            }
            warning.accept("FXChat mute lookup failed, will retry: " + failure.getMessage());
        } finally {
            synchronized (this) {
                running = false;
                pump();
            }
        }
    }

    private Map<UUID, PersonalMute> readBatch(Connection connection, Set<UUID> ids) throws SQLException {
        String params = String.join(",", Collections.nCopies(ids.size(), "?"));
        String sql = "SELECT player_uuid, player_name, reason, muted_by, muted_at, expires_at "
                + "FROM fxchat_mutes WHERE player_uuid IN (" + params + ") AND (expires_at = 0 OR expires_at > ?)";
        Map<UUID, PersonalMute> results = new HashMap<>();
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            int index = 1;
            for (UUID id : ids) query.setString(index++, id.toString());
            query.setLong(index, System.currentTimeMillis());
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    try {
                        MuteRecord record = MuteService.readRecord(rows);
                        results.put(record.playerId(), new PersonalMute(false, record));
                    } catch (IllegalArgumentException invalid) {
                        UUID id = UUID.fromString(rows.getString("player_uuid"));
                        results.put(id, PersonalMute.PENDING);
                        boolean first;
                        synchronized (this) {
                            first = sessions.containsKey(id) && invalidRows.add(id);
                        }
                        if (first) warning.accept("Invalid mute record for " + id + ": " + invalid.getMessage());
                    }
                }
            }
        }
        return results;
    }

    @Override
    public synchronized void close() {
        closed = true;
        pending.clear();
        sessions.clear();
        invalidRows.clear();
    }
}
