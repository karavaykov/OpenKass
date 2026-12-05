package Kass;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

// Работа с пользователями. Пароли хранятся только в виде стойких хешей.
public class UsersDB {
    private final Connection connection;
    private static final Logger logger = LoggerFactory.getLogger(UsersDB.class);

    private static final String HASH_PREFIX = "pbkdf2-sha256";
    private static final int ITERATIONS = 210_000;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 256;
    private static final SecureRandom RANDOM = new SecureRandom();

    public UsersDB(Connection connection) {
        this.connection = connection;
    }

    public void createUser(String username, char[] password, String role) throws SQLException {
        String sql = "INSERT INTO Users (username, password, role) VALUES (?, ?, ?)";
        String passwordHash = hashPassword(password);
        try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
            pstmt.setString(1, username);
            pstmt.setString(2, passwordHash);
            pstmt.setString(3, role);
            pstmt.executeUpdate();
            logger.info("Пользователь {} добавлен в систему.", username);
        } catch (SQLException e) {
            logger.error("Ошибка при добавлении пользователя {}: {}", username, e.getMessage(), e);
            throw e;
        }
    }

    /** Проверяет пароль по сохранённому PBKDF2-хешу. */
    public boolean authenticate(String username, char[] password) throws SQLException {
        String sql = "SELECT password FROM Users WHERE username = ?";
        try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
            pstmt.setString(1, username);
            try (ResultSet rs = pstmt.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }

                String storedPassword = rs.getString("password");
                if (storedPassword == null || !storedPassword.startsWith(HASH_PREFIX + "$")) {
                    return false;
                }
                return verifyPassword(password, storedPassword);
            }
        } catch (SQLException e) {
            logger.error("Ошибка при проверке пароля пользователя {}: {}", username, e.getMessage(), e);
            throw e;
        }
    }

    /**
     * Однократно переводит существующие открытые пароли на PBKDF2-хеши.
     * Вызывается при запуске приложения до показа формы авторизации.
     */
    public void migrateLegacyPasswords() throws SQLException {
        if (!connection.getAutoCommit()) {
            throw new SQLException("Миграция паролей требует соединения с включённым auto-commit.");
        }

        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS AppMigrations "
                    + "(migration TEXT PRIMARY KEY NOT NULL)");
            statement.execute("PRAGMA secure_delete = ON");
        }

        if (isPasswordMigrationCompleted()) {
            logger.info("Миграция паролей уже выполнена ранее.");
            return;
        }

        List<LegacyPassword> legacyPasswords = new ArrayList<>();
        String selectSql = "SELECT id, password FROM Users";
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(selectSql)) {
            while (rs.next()) {
                String storedPassword = rs.getString("password");
                if (storedPassword != null && !storedPassword.startsWith(HASH_PREFIX + "$")) {
                    legacyPasswords.add(new LegacyPassword(rs.getInt("id"), storedPassword));
                }
            }
        }

        String updateSql = "UPDATE Users SET password = ? WHERE id = ? AND password = ?";
        try (PreparedStatement update = connection.prepareStatement(updateSql)) {
            for (LegacyPassword legacy : legacyPasswords) {
                char[] legacyPassword = legacy.password().toCharArray();
                try {
                    update.setString(1, hashPassword(legacyPassword));
                    update.setInt(2, legacy.id());
                    update.setString(3, legacy.password());
                    update.addBatch();
                } finally {
                    Arrays.fill(legacyPassword, '\0');
                }
            }
            update.executeBatch();
        }

        // VACUUM пересоздаёт файл SQLite и удаляет старые страницы,
        // в которых могли сохраниться прежние открытые пароли.
        try (Statement statement = connection.createStatement()) {
            statement.execute("VACUUM");
        }

        try (PreparedStatement marker = connection.prepareStatement(
                "INSERT INTO AppMigrations (migration) VALUES (?)")) {
            marker.setString(1, "password_hashing_v1");
            marker.executeUpdate();
        }

        logger.info("Проверка и миграция старых паролей завершена. Обновлено записей: {}",
                legacyPasswords.size());
    }

    private boolean isPasswordMigrationCompleted() throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM AppMigrations WHERE migration = ?")) {
            statement.setString(1, "password_hashing_v1");
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    private record LegacyPassword(int id, String password) { }

    public List<User> getAllUsers() throws SQLException {
        List<User> users = new ArrayList<>();
        String sql = "SELECT id, username, role FROM Users";
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                users.add(new User(
                        rs.getInt("id"),
                        rs.getString("username"),
                        rs.getString("role")
                ));
            }
            logger.info("Получено {} пользователей из базы.", users.size());
        } catch (SQLException e) {
            logger.error("Ошибка при получении списка пользователей: {}", e.getMessage(), e);
            throw e;
        }
        return users;
    }

    public User getUserById(int id) throws SQLException {
        String sql = "SELECT id, username, role FROM Users WHERE id = ?";
        try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
            pstmt.setInt(1, id);
            try (ResultSet rs = pstmt.executeQuery()) {
                if (rs.next()) {
                    User user = new User(
                            rs.getInt("id"),
                            rs.getString("username"),
                            rs.getString("role")
                    );
                    logger.info("Получен пользователь по ID {}: {}", id, user.username);
                    return user;
                }
                logger.warn("Пользователь с ID {} не найден.", id);
                return null;
            }
        } catch (SQLException e) {
            logger.error("Ошибка при получении пользователя по ID {}: {}", id, e.getMessage(), e);
            throw e;
        }
    }

    public boolean updateUser(int id, String username, char[] password, String role) throws SQLException {
        String sql = "UPDATE Users SET username = ?, password = ?, role = ? WHERE id = ?";
        try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
            pstmt.setString(1, username);
            pstmt.setString(2, hashPassword(password));
            pstmt.setString(3, role);
            pstmt.setInt(4, id);
            int rowsAffected = pstmt.executeUpdate();
            if (rowsAffected > 0) {
                logger.info("Пользователь с ID {} успешно обновлён.", id);
            } else {
                logger.warn("Пользователь с ID {} не найден при обновлении.", id);
            }
            return rowsAffected > 0;
        } catch (SQLException e) {
            logger.error("Ошибка при обновлении пользователя с ID {}: {}", id, e.getMessage(), e);
            throw e;
        }
    }

    public boolean deleteUser(int id) throws SQLException {
        String sql = "DELETE FROM Users WHERE id = ?";
        try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
            pstmt.setInt(1, id);
            int rowsAffected = pstmt.executeUpdate();
            if (rowsAffected > 0) {
                logger.info("Пользователь с ID {} успешно удалён.", id);
            } else {
                logger.warn("Пользователь с ID {} не найден при удалении.", id);
            }
            return rowsAffected > 0;
        } catch (SQLException e) {
            logger.error("Ошибка при удалении пользователя с ID {}: {}", id, e.getMessage(), e);
            throw e;
        }
    }

    private static String hashPassword(char[] password) {
        byte[] salt = new byte[SALT_BYTES];
        byte[] hash = null;
        RANDOM.nextBytes(salt);
        try {
            hash = deriveKey(password, salt, ITERATIONS);
            return HASH_PREFIX + "$" + ITERATIONS + "$"
                    + Base64.getEncoder().withoutPadding().encodeToString(salt) + "$"
                    + Base64.getEncoder().withoutPadding().encodeToString(hash);
        } finally {
            Arrays.fill(salt, (byte) 0);
            if (hash != null) {
                Arrays.fill(hash, (byte) 0);
            }
        }
    }

    private static boolean verifyPassword(char[] password, String storedHash) {
        byte[] salt = null;
        byte[] expectedHash = null;
        byte[] actualHash = null;
        try {
            String[] parts = storedHash.split("\\$", -1);
            if (parts.length != 4 || !HASH_PREFIX.equals(parts[0])) {
                return false;
            }
            int iterations = Integer.parseInt(parts[1]);
            if (iterations < 100_000 || iterations > 2_000_000) {
                return false;
            }
            salt = Base64.getDecoder().decode(parts[2]);
            expectedHash = Base64.getDecoder().decode(parts[3]);
            if (salt.length != SALT_BYTES || expectedHash.length != KEY_BITS / 8) {
                return false;
            }
            actualHash = deriveKey(password, salt, iterations);
            return MessageDigest.isEqual(expectedHash, actualHash);
        } catch (IllegalArgumentException e) {
            return false;
        } finally {
            if (salt != null) Arrays.fill(salt, (byte) 0);
            if (expectedHash != null) Arrays.fill(expectedHash, (byte) 0);
            if (actualHash != null) Arrays.fill(actualHash, (byte) 0);
        }
    }

    private static byte[] deriveKey(char[] password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, KEY_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Не удалось создать хеш пароля.", e);
        } finally {
            spec.clearPassword();
        }
    }

    // Данные пароля намеренно не входят в объект, используемый интерфейсом.
    public static class User {
        public final int id;
        public final String username;
        public final String role;

        public User(int id, String username, String role) {
            this.id = id;
            this.username = username;
            this.role = role;
        }
    }
}