package com.dirges.fxchat.bukkit.moderation;

import com.dirges.fxchat.bukkit.config.DatabaseSettings;
import com.dirges.fxchat.bukkit.scheduler.SchedulerFacade;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MuteService implements AutoCloseable {
    private static final Pattern DURATION = Pattern.compile(
            "^(\\d+)(秒|分|分钟|小时|时|天|周|s|m|h|d|w)?$", Pattern.CASE_INSENSITIVE);
    private static final long SECOND = 1_000L;
    private static final long MINUTE = 60L * SECOND;
    private static final long HOUR = 60L * MINUTE;
    private static final long DAY = 24L * HOUR;
    private static final long WEEK = 7L * DAY;
    private static final long EXPIRED_CLEANUP_INTERVAL_TICKS = 20L * 60L;
    private static final long SHARED_POLL_TICKS = 20L;

    private final File dataFolder;
    private final DatabaseSettings database;
    private final SchedulerFacade scheduler;
    private final Consumer<String> warning;
    private final ConcurrentHashMap<UUID, MuteRecord> active = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, MuteRecord> pendingRemote = new ConcurrentHashMap<>();
    private volatile GlobalMuteRecord global;
    private final AtomicBoolean ready = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean cleanupWriteInFlight = new AtomicBoolean();
    private final AtomicBoolean initializing = new AtomicBoolean();
    private final SharedMuteChecks shared;
    private volatile SchedulerFacade.CancellableTask retryTask = SchedulerFacade.CancellableTask.NOOP;
    private volatile SchedulerFacade.CancellableTask sharedPollTask = SchedulerFacade.CancellableTask.NOOP;

    private volatile SchedulerFacade.CancellableTask expiredCleanupTask = SchedulerFacade.CancellableTask.NOOP;

    public MuteService(
            File dataFolder,
            DatabaseSettings database,
            SchedulerFacade scheduler,
            Consumer<String> warning
    ) {
        this.dataFolder = dataFolder;
        this.database = database;
        this.scheduler = scheduler;
        this.warning = warning;
        shared = "mysql".equals(database.type())
                ? new SharedMuteChecks(scheduler, () -> database.openForMuteCheck(dataFolder), warning) : null;
    }

    public void start() {
        expiredCleanupTask = scheduler.runGlobalAtFixedRate(
                this::cleanupExpiredRecords,
                EXPIRED_CLEANUP_INTERVAL_TICKS,
                EXPIRED_CLEANUP_INTERVAL_TICKS
        );
        retryTask = scheduler.runGlobalAtFixedRate(this::initialize, 100L, 100L);
        if (shared != null) {
            sharedPollTask = scheduler.runGlobalAtFixedRate(shared::pollOnline, SHARED_POLL_TICKS, SHARED_POLL_TICKS);
        }
        initialize();
    }

    private void initialize() {
        if (closed.get() || ready.get() || !initializing.compareAndSet(false, true)) return;
        scheduler.runAsync(() -> {
            if (closed.get()) {
                return;
            }
            try (Connection connection = database.openForMuteCheck(dataFolder)) {
                createSchema(connection);
                deleteExpired(connection, System.currentTimeMillis());
                if (shared == null) loadActive(connection, System.currentTimeMillis());
                loadGlobal(connection, System.currentTimeMillis());
                for (MuteRecord record : pendingRemote.values()) {
                    saveRecord(connection, record);
                }
                if (closed.get()) {
                    active.clear();
                    pendingRemote.clear();
                    return;
                }
                pendingRemote.clear();
                ready.set(true);
                if (shared != null) shared.start();
            } catch (SQLException exception) {
                warning.accept("FXChat mute database initialization failed: " + exception.getMessage());
            } finally {
                initializing.set(false);
            }
        });
    }

    public boolean ready() {
        return !ready.get() || closed.get();
    }

    public void join(UUID id) {
        if (shared != null) shared.join(id);
    }

    public void quit(UUID id) {
        if (shared != null) shared.quit(id);
    }

    public void refreshSessions() {
        if (shared != null) shared.refreshAll();
    }

    public record PersonalMute(boolean pending, MuteRecord record) {
        public static final PersonalMute PENDING = new PersonalMute(true, null);
        public static final PersonalMute CLEAR = new PersonalMute(false, null);
    }

    public PersonalMute personal(UUID id) {
        if (closed.get() || !ready.get()) return PersonalMute.PENDING;
        if (shared != null) return shared.personal(id);
        MuteRecord record = active(id);
        return record == null ? PersonalMute.CLEAR : new PersonalMute(false, record);
    }

    public MuteRecord active(UUID playerId) {
        if (closed.get()) {
            return null;
        }
        if (shared != null) return shared.personal(playerId).record();
        MuteRecord record = active.get(playerId);
        if (record != null && record.activeAt(System.currentTimeMillis())
                && active.remove(playerId, record)) {
            scheduler.runAsync(() -> deleteRecord(playerId));
            return null;
        }
        return record;
    }

    public GlobalMuteRecord global() {
        GlobalMuteRecord record = global;
        if (record != null && record.activeAt(System.currentTimeMillis())) {
            global = null;
            scheduler.runAsync(this::deleteGlobal);
            return null;
        }
        return record;
    }

    public void saveGlobal(GlobalMuteRecord record, Runnable success, Consumer<Throwable> failure) {
        if (ready()) {
            failure.accept(new IllegalStateException("Mute database is not ready"));
            return;
        }
        scheduler.runAsync(() -> {
            try (Connection connection = database.open(dataFolder)) {
                saveGlobalRecord(connection, record);
                if (!closed.get()) global = record;
                success.run();
            } catch (Throwable exception) {
                failure.accept(exception);
            }
        });
    }

    public void clearGlobal(Runnable success, Consumer<Throwable> failure) {
        if (ready()) {
            failure.accept(new IllegalStateException("Mute database is not ready"));
            return;
        }
        scheduler.runAsync(() -> {
            try (Connection connection = database.open(dataFolder);
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM fxchat_global_mute");
                global = null;
                success.run();
            } catch (Throwable exception) {
                failure.accept(exception);
            }
        });
    }

    public void save(
            MuteRecord record,
            Consumer<MuteRecord> success,
            Consumer<Throwable> failure
    ) {
        if (ready()) {
            failure.accept(new IllegalStateException("Mute database is not ready"));
            return;
        }
        scheduler.runAsync(() -> {
            try (Connection connection = database.open(dataFolder)) {
                saveRecord(connection, record);
                if (closed.get()) {
                    return;
                }
                if (shared != null) shared.changed(record.playerId());
                else active.put(record.playerId(), record);
                success.accept(record);
            } catch (Throwable exception) {
                failure.accept(exception);
            }
        });
    }

    public void applyRemote(MuteRecord record) {
        if (closed.get() || record.activeAt(System.currentTimeMillis())) {
            return;
        }
        // The origin committed before notifying Velocity. Replaying older packets into
        // the shared table could resurrect an expired or removed mute.
        if (shared != null) {
            shared.changed(record.playerId());
            return;
        }
        active.put(record.playerId(), record);
        if (ready()) {
            pendingRemote.put(record.playerId(), record);
            return;
        }
        scheduler.runAsync(() -> {
            try (Connection connection = database.open(dataFolder)) {
                saveRecord(connection, record);
            } catch (SQLException exception) {
                warning.accept("Could not persist remote mute for " + record.playerName()
                        + ": " + exception.getMessage());
            }
        });
    }

    public static DurationSpec parseDuration(String raw, long now) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (value.equals("永久") || value.equals("永远") || value.equals("perm")
                || value.equals("permanent") || value.equals("forever") || value.equals("0")) {
            return new DurationSpec(0L, "永久");
        }
        Matcher matcher = DURATION.matcher(value);
        if (!matcher.matches()) {
            return null;
        }
        try {
            long amount = Long.parseLong(matcher.group(1));
            String unit = matcher.group(2);
            long multiplier = unit == null || unit.equals("s") || unit.equals("秒")
                    ? SECOND
                    : unit.equals("m") || unit.equals("分") || unit.equals("分钟") ? MINUTE
                    : unit.equals("h") || unit.equals("时") || unit.equals("小时") ? HOUR
                    : unit.equals("d") || unit.equals("天") ? DAY : WEEK;
            long expiresAt = calculateExpiresAt(now, amount, multiplier);
            if (expiresAt <= now) {
                return null;
            }
            return new DurationSpec(expiresAt, value);
        } catch (ArithmeticException | NumberFormatException exception) {
            return null;
        }
    }

    private static long calculateExpiresAt(long now, long amount, long multiplier) {
        return Math.addExact(now, Math.multiplyExact(amount, multiplier));
    }

    public static String remaining(MuteRecord record, long now) {
        return remaining(record.expiresAt(), now);
    }

    public static String remaining(long expiresAt, long now) {
        if (expiresAt == 0) {
            return "永久";
        }
        long remainingMillis = Math.max(0L, expiresAt - now);
        long seconds = Math.max(1L, remainingMillis / SECOND
                + (remainingMillis % SECOND == 0 ? 0L : 1L));
        long days = seconds / 86_400L;
        seconds %= 86_400L;
        long hours = seconds / 3_600L;
        seconds %= 3_600L;
        long minutes = seconds / 60L;
        seconds %= 60L;
        StringBuilder result = new StringBuilder();
        if (days > 0) {
            result.append(days).append('d');
        }
        if (hours > 0) {
            appendPart(result, hours, 'h');
        }
        if (minutes > 0) {
            appendPart(result, minutes, 'm');
        }
        if (seconds > 0 || result.isEmpty()) {
            appendPart(result, seconds, 's');
        }
        return result.toString();
    }

    private static void appendPart(StringBuilder result, long value, char unit) {
        if (!result.isEmpty()) {
            result.append(' ');
        }
        result.append(value).append(unit);
    }

    private void createSchema(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS fxchat_mutes ("
                    + "player_uuid VARCHAR(36) PRIMARY KEY,"
                    + "player_name VARCHAR(64) NOT NULL,"
                    + "reason VARCHAR(512) NOT NULL,"
                    + "muted_by VARCHAR(64) NOT NULL,"
                    + "muted_at BIGINT NOT NULL,"
                    + "expires_at BIGINT NOT NULL"
                    + ")");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS fxchat_global_mute ("
                    + "id INT PRIMARY KEY, reason VARCHAR(512) NOT NULL, muted_by VARCHAR(64) NOT NULL,"
                    + "muted_at BIGINT NOT NULL, expires_at BIGINT NOT NULL)");
        }
    }

    private void loadActive(Connection connection, long now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT player_uuid, player_name, reason, muted_by, muted_at, expires_at "
                        + "FROM fxchat_mutes WHERE expires_at = 0 OR expires_at > ?")) {
            statement.setLong(1, now);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    MuteRecord record = readRecord(result);
                    active.put(record.playerId(), record);
                }
            }
        }
    }

    private void loadGlobal(Connection connection, long now) throws SQLException {
        global = null;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT reason, muted_by, muted_at, expires_at FROM fxchat_global_mute WHERE id = 1")) {
            try (ResultSet result = statement.executeQuery()) {
                if (result.next()) {
                    GlobalMuteRecord record = new GlobalMuteRecord(result.getString("reason"),
                            result.getString("muted_by"), result.getLong("muted_at"), result.getLong("expires_at"));
                    if (record.activeAt(now)) deleteGlobal(connection);
                    else global = record;
                }
            }
        }
    }

    private void deleteExpired(Connection connection, long now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM fxchat_mutes WHERE expires_at <> 0 AND expires_at <= ?")) {
            statement.setLong(1, now);
            statement.executeUpdate();
        }
    }

    private void saveRecord(Connection connection, MuteRecord record) throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM fxchat_mutes WHERE player_uuid = ?")) {
                delete.setString(1, record.playerId().toString());
                delete.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO fxchat_mutes "
                            + "(player_uuid, player_name, reason, muted_by, muted_at, expires_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?)")) {
                insert.setString(1, record.playerId().toString());
                insert.setString(2, record.playerName());
                insert.setString(3, record.reason());
                insert.setString(4, record.mutedBy());
                insert.setLong(5, record.mutedAt());
                insert.setLong(6, record.expiresAt());
                insert.executeUpdate();
            }
            connection.commit();
        } catch (SQLException exception) {
            connection.rollback();
            throw exception;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    private void saveGlobalRecord(Connection connection, GlobalMuteRecord record) throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            try (Statement delete = connection.createStatement()) {
                delete.executeUpdate("DELETE FROM fxchat_global_mute");
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO fxchat_global_mute (id, reason, muted_by, muted_at, expires_at) VALUES (1, ?, ?, ?, ?)")) {
                insert.setString(1, record.reason());
                insert.setString(2, record.mutedBy());
                insert.setLong(3, record.mutedAt());
                insert.setLong(4, record.expiresAt());
                insert.executeUpdate();
            }
            connection.commit();
        } catch (SQLException exception) {
            connection.rollback();
            throw exception;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    private void deleteGlobal() {
        try (Connection connection = database.open(dataFolder)) {
            deleteGlobal(connection);
        } catch (SQLException exception) {
            warning.accept("Could not remove expired global mute: " + exception.getMessage());
        }
    }

    private static void deleteGlobal(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM fxchat_global_mute");
        }
    }

    private void deleteRecord(UUID playerId) {
        if (ready() || closed.get()) {
            return;
        }
        try (Connection connection = database.open(dataFolder);
             PreparedStatement statement = connection.prepareStatement(
                     "DELETE FROM fxchat_mutes WHERE player_uuid = ? AND expires_at <> 0 AND expires_at <= ?")) {
            statement.setString(1, playerId.toString());
            statement.setLong(2, System.currentTimeMillis());
            statement.executeUpdate();
        } catch (SQLException exception) {
            warning.accept("Could not remove expired mute for " + playerId + ": " + exception.getMessage());
        }
    }

    private void cleanupExpiredRecords() {
        if (closed.get()) {
            return;
        }
        long now = System.currentTimeMillis();
        active.entrySet().removeIf(entry -> entry.getValue().activeAt(now));
        if (!ready.get() || !cleanupWriteInFlight.compareAndSet(false, true)) {
            return;
        }
        scheduler.runAsync(() -> {
            try (Connection connection = database.open(dataFolder)) {
                deleteExpired(connection, now);
                loadGlobal(connection, now);
            } catch (SQLException exception) {
                if (!closed.get()) {
                    warning.accept("Could not remove expired mutes: " + exception.getMessage());
                }
            } finally {
                cleanupWriteInFlight.set(false);
            }
        });
    }

    static MuteRecord readRecord(ResultSet result) throws SQLException {
        return new MuteRecord(
                UUID.fromString(result.getString("player_uuid")),
                result.getString("player_name"),
                result.getString("reason"),
                result.getString("muted_by"),
                result.getLong("muted_at"),
                result.getLong("expires_at")
        );
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            retryTask.cancel();
            retryTask = SchedulerFacade.CancellableTask.NOOP;
            sharedPollTask.cancel();
            sharedPollTask = SchedulerFacade.CancellableTask.NOOP;
            if (shared != null) shared.close();
            expiredCleanupTask.cancel();
            expiredCleanupTask = SchedulerFacade.CancellableTask.NOOP;
            ready.set(false);
            active.clear();
            pendingRemote.clear();
            global = null;
        }
    }

    public record DurationSpec(long expiresAt, String display) {
    }
}
