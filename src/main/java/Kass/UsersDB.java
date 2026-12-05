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

    /**
     * Проверяет пароль. При успешном входе со старым открытым паролем
     * автоматически заменяет его на PBKDF2-хеш.
     */
    public boolean authenticate(String username, char[] password) throws SQLException {
        String sql = "SELECT id, password FROM Users WHERE username = ?";
        try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
            pstmt.setString(1, username);
            try (ResultSet rs = pstmt.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }

                int userId = rs.getInt("id");
                String storedPassword = rs.getString("password");
                if (storedPassword == null) {
                    return false;
                }

                if (storedPassword.startsWith(HASH_PREFIX + "$")) {
                    return verifyPassword(password, storedPassword);
                }

                // Совместимость с существующими базами, где пароль был открытым.
                if (!MessageDigest.isEqual(
                        new String(password).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        storedPassword.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                    return false;
                }

                String upgradedHash = hashPassword(password);
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE Users SET password = ? WHERE id = ? AND password = ?")) {
                    update.setString(1, upgradedHash);
                    update.setInt(2, userId);
                    update.setString(3, storedPassword);
                    update.executeUpdate();
                }
                logger.info("Пароль пользователя {} переведён на защищённое хранение.", username);
                return true;
            }
        } catch (SQLException e) {
            logger.error("Ошибка при проверке пароля пользователя {}: {}", username, e.getMessage(), e);
            throw e;
        }
    }

    /**
     * Однократно переводит все существующие открытые пароли на PBKDF2-хеши.
     * Вызывается при запуске приложения до показа формы авторизации.
     */
    public void migrateLegacyPasswords() throws SQLException {
        List<String[]> legacyPasswords = new ArrayList<>();
        String selectSql = "SELECT id, password FROM Users";
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(selectSql)) {
            while (rs.next()) {
                String storedPassword = rs.getString("password");
                if (storedPassword != null && !storedPassword.startsWith(HASH_PREFIX + "$")) {
                    legacyPasswords.add(new String[]{String.valueOf(rs.getInt("id")), storedPassword});
                }
            }
        }

        String updateSql = "UPDATE Users SET password = ? WHERE id = ? AND password = ?";
        try (PreparedStatement update = connection.prepareStatement(updateSql)) {
            for (String[] legacy : legacyPasswords) {
                update.setString(1, hashPassword(legacy[1].toCharArray()));
                update.setInt(2, Integer.parseInt(legacy[0]));
                update.setString(3, legacy[1]);
                update.addBatch();
            }
            update.executeBatch();
        }
        logger.info("Проверка и миграция старых паролей завершена. Обновлено записей: {}", legacyPasswords.size());
    }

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
        RANDOM.nextBytes(salt);
        byte[] hash = deriveKey(password, salt, ITERATIONS);
        return HASH_PREFIX + "$" + ITERATIONS + "$"
                + Base64.getEncoder().withoutPadding().encodeToString(salt) + "$"
                + Base64.getEncoder().withoutPadding().encodeToString(hash);
    }

    private static boolean verifyPassword(char[] password, String storedHash) {
        try {
            String[] parts = storedHash.split("\\$", -1);
            if (parts.length != 4 || !HASH_PREFIX.equals(parts[0])) {
                return false;
            }
            int iterations = Integer.parseInt(parts[1]);
            if (iterations < 100_000 || iterations > 2_000_000) {
                return false;
            }
            byte[] salt = Base64.getDecoder().decode(parts[2]);
            byte[] expectedHash = Base64.getDecoder().decode(parts[3]);
            if (salt.length < 16 || expectedHash.length != KEY_BITS / 8) {
                return false;
            }
            byte[] actualHash = deriveKey(password, salt, iterations);
            return MessageDigest.isEqual(expectedHash, actualHash);
        } catch (IllegalArgumentException e) {
            return false;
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
