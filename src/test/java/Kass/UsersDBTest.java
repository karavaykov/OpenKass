package Kass;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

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

        try (PreparedStatement query = connection.prepareStatement(
                "SELECT password FROM Users WHERE username = ?")) {
            query.setString(1, "cashier");
            try (ResultSet rs = query.executeQuery()) {
                assertTrue(rs.next());
                String stored = rs.getString("password");
                assertTrue(stored.startsWith("pbkdf2-sha256$"));
                assertNotEquals("cashier-secret", stored);
            }
        }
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
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO Users (username, password, role) VALUES (?, ?, ?)")) {
            insert.setString(1, "legacy-cashier");
            insert.setString(2, "old-password");
            insert.setString(3, "User");
            insert.executeUpdate();
        }

        usersDB.migrateLegacyPasswords();

        String stored = readPasswordHash("legacy-cashier");
        assertTrue(stored.startsWith("pbkdf2-sha256$"));
        assertNotEquals("old-password", stored);
        assertTrue(usersDB.authenticate("legacy-cashier", "old-password".toCharArray()));
        assertFalse(usersDB.authenticate("legacy-cashier", "incorrect".toCharArray()));
    }

    @Test
    void authenticationRejectsPlaintextRecordsUntilMigration() throws Exception {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO Users (username, password, role) VALUES (?, ?, ?)")) {
            insert.setString(1, "not-migrated");
            insert.setString(2, "plain-password");
            insert.setString(3, "User");
            insert.executeUpdate();
        }

        assertFalse(usersDB.authenticate("not-migrated", "plain-password".toCharArray()));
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
