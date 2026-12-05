package Kass;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class UsersDBTest {
    private Connection connection;
    private UsersDB usersDB;

    @BeforeEach
    void setUp() throws Exception {
        connection = DriverManager.getConnection("jdbc:sqlite::memory:");
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE Users (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        username TEXT NOT NULL UNIQUE,
                        password TEXT NOT NULL,
                        role TEXT NOT NULL
                    )
                    """);
        }
        usersDB = new UsersDB(connection);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (connection != null) {
            connection.close();
        }
    }

    @Test
    void createUserStoresHashInsteadOfPlaintext() throws Exception {
        char[] password = "cashier-secret".toCharArray();
        usersDB.createUser("cashier", password, "User");

        String stored = readPasswordHash("cashier");
        assertTrue(stored.startsWith("pbkdf2-sha256$"));
        assertNotEquals("cashier-secret", stored);
        assertTrue(usersDB.authenticate("cashier", "cashier-secret".toCharArray()));
        assertFalse(usersDB.authenticate("cashier", "wrong-password".toCharArray()));
    }

    @Test
    void eachUserGetsAnIndependentSalt() throws Exception {
        usersDB.createUser("cashier1", "same-password".toCharArray(), "User");
        usersDB.createUser("cashier2", "same-password".toCharArray(), "User");

        String first = readPasswordHash("cashier1");
        String second = readPasswordHash("cashier2");
        assertNotEquals(first, second);
    }

    @Test
    void migratesExistingPlaintextPasswords() throws Exception {
        insertUser("legacy-cashier", "old-password");

        usersDB.migrateLegacyPasswords();

        String stored = readPasswordHash("legacy-cashier");
        assertTrue(stored.startsWith("pbkdf2-sha256$"));
        assertNotEquals("old-password", stored);
        assertTrue(usersDB.authenticate("legacy-cashier", "old-password".toCharArray()));
        assertFalse(usersDB.authenticate("legacy-cashier", "incorrect".toCharArray()));
    }

    @Test
    void migrationCanBeRunMoreThanOnce() throws Exception {
        insertUser("legacy-cashier", "old-password");

        usersDB.migrateLegacyPasswords();
        String firstHash = readPasswordHash("legacy-cashier");

        usersDB.migrateLegacyPasswords();

        assertEquals(firstHash, readPasswordHash("legacy-cashier"));
    }

    @Test
    void authenticationRejectsPlaintextRecordsUntilMigration() throws Exception {
        insertUser("not-migrated", "plain-password");

        assertFalse(usersDB.authenticate("not-migrated", "plain-password".toCharArray()));
    }

    @Test
    void authenticationRejectsMalformedHash() throws Exception {
        insertUser("malformed", "pbkdf2-sha256$not-a-number$invalid$invalid");

        assertFalse(usersDB.authenticate("malformed", "password".toCharArray()));
    }

    @Test
    void migrationRemovesOldPasswordTextFromDatabaseFile() throws Exception {
        Path databaseFile = Files.createTempFile("openkass-migration-", ".db");
        String legacyPassword = "legacy-password-to-remove";
        try {
            try (Connection fileConnection = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
                 Statement statement = fileConnection.createStatement()) {
                statement.execute("""
                        CREATE TABLE Users (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            username TEXT NOT NULL UNIQUE,
                            password TEXT NOT NULL,
                            role TEXT NOT NULL
                        )
                        """);
                try (PreparedStatement insert = fileConnection.prepareStatement(
                        "INSERT INTO Users (username, password, role) VALUES (?, ?, ?)")) {
                    insert.setString(1, "file-user");
                    insert.setString(2, legacyPassword);
                    insert.setString(3, "User");
                    insert.executeUpdate();
                }
                new UsersDB(fileConnection).migrateLegacyPasswords();
            }

            String databaseContents = new String(Files.readAllBytes(databaseFile), StandardCharsets.ISO_8859_1);
            assertFalse(databaseContents.contains(legacyPassword),
                    "После VACUUM открытый пароль не должен оставаться в файле базы данных");
        } finally {
            Files.deleteIfExists(databaseFile);
        }
    }

    @Test
    void updatingUserAlsoStoresHash() throws Exception {
        insertUser("cashier", "old-password");
        int userId = readUserId("cashier");

        assertTrue(usersDB.updateUser(userId, "cashier", "new-password".toCharArray(), "User"));

        assertTrue(readPasswordHash("cashier").startsWith("pbkdf2-sha256$"));
        assertTrue(usersDB.authenticate("cashier", "new-password".toCharArray()));
        assertFalse(usersDB.authenticate("cashier", "old-password".toCharArray()));
    }

    private void insertUser(String username, String password) throws Exception {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO Users (username, password, role) VALUES (?, ?, ?)")) {
            insert.setString(1, username);
            insert.setString(2, password);
            insert.setString(3, "User");
            insert.executeUpdate();
        }
    }

    private int readUserId(String username) throws Exception {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT id FROM Users WHERE username = ?")) {
            query.setString(1, username);
            try (ResultSet rs = query.executeQuery()) {
                assertTrue(rs.next());
                return rs.getInt("id");
            }
        }
    }

    private String readPasswordHash(String username) throws Exception {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT password FROM Users WHERE username = ?")) {
            query.setString(1, username);
            try (ResultSet rs = query.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString("password");
            }
        }
    }
}