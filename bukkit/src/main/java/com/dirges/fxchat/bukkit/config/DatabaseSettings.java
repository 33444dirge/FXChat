package com.dirges.fxchat.bukkit.config;

import com.mysql.cj.jdbc.AbandonedConnectionCleanupThread;
import com.mysql.cj.jdbc.NonRegisteringDriver;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Properties;
import java.util.function.Consumer;

public record DatabaseSettings(
        String type,
        String h2File,
        String mysqlHost,
        int mysqlPort,
        String mysqlDatabase,
        String mysqlUsername,
        String mysqlPassword,
        boolean mysqlSsl
) {
    private static volatile boolean stopping;
    private static volatile boolean mysqlUsed;

    public static void startDrivers() {
        stopping = false;
    }

    public static void stopDrivers() {
        stopping = true;
        if (mysqlUsed) {
            stopMysqlCleaner();
        }
    }

    private static void stopMysqlCleaner() {
        if (AbandonedConnectionCleanupThread.class.getClassLoader() == DatabaseSettings.class.getClassLoader()) {
            AbandonedConnectionCleanupThread.uncheckedShutdown();
        }
    }

    public static DatabaseSettings load(File file, Consumer<String> warning) {
        FileConfiguration config = YamlConfiguration.loadConfiguration(file);
        String type = config.getString("type", "h2").trim().toLowerCase(Locale.ROOT);
        if (!type.equals("h2") && !type.equals("mysql")) {
            warning.accept("Unknown database type " + type + "; using h2.");
            type = "h2";
        }
        return new DatabaseSettings(
                type,
                config.getString("h2.file", "data/fxchat").trim(),
                config.getString("mysql.host", "127.0.0.1").trim(),
                Math.clamp(config.getInt("mysql.port", 3306), 1, 65535),
                config.getString("mysql.database", "fxchat").trim(),
                config.getString("mysql.username", "root").trim(),
                config.getString("mysql.password", ""),
                config.getBoolean("mysql.use-ssl", false)
        );
    }

    public Connection open(File dataFolder) throws SQLException {
        return open(dataFolder, false);
    }

    public Connection openForMuteCheck(File dataFolder) throws SQLException {
        return open(dataFolder, true);
    }

    private Connection open(File dataFolder, boolean muteCheck) throws SQLException {
        if (stopping) {
            throw new SQLException("FXChat is stopping");
        }
        if (type.equals("mysql")) {
            NonRegisteringDriver driver = new NonRegisteringDriver();
            mysqlUsed = true;
            if (stopping) {
                stopMysqlCleaner();
                throw new SQLException("FXChat is stopping");
            }
            String url = "jdbc:mysql://" + mysqlHost + ":" + mysqlPort + "/" + mysqlDatabase
                    + "?useSSL=" + mysqlSsl
                    + "&serverTimezone=UTC&useUnicode=true&characterEncoding=UTF-8"
                    + "&connectionCollation=utf8mb4_unicode_ci";
            Properties properties = new Properties();
            if (muteCheck) {
                properties.setProperty("connectTimeout", "3000");
                properties.setProperty("socketTimeout", "5000");
            }
            properties.setProperty("user", mysqlUsername);
            properties.setProperty("password", mysqlPassword);
            return driver.connect(url, properties);
        }

        File database = new File(h2File.isBlank() ? "data/fxchat" : h2File);
        if (!database.isAbsolute()) {
            database = new File(dataFolder, database.getPath());
        }
        File parent = database.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new SQLException("Could not create H2 database directory: " + parent);
        }
        return LocalH2.DRIVER.connect(
                "jdbc:h2:file:" + database.getAbsolutePath().replace('\\', '/')
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", new Properties()
        );
    }

    private static final class LocalH2 {
        private static final org.h2.Driver DRIVER = createDriver();

        private static org.h2.Driver createDriver() {
            org.h2.Driver driver = new org.h2.Driver();
            // H2's static initializer registers its singleton in the JVM's DriverManager.
            // Use this loader's driver directly so unloading FXChat can release its class loader.
            org.h2.Driver.unload();
            return driver;
        }
    }
}
