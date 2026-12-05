package Kass;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

class BundledDatabaseMigrationTest {
    @Test
    void bundledDatabaseIsMigratedAndContainsNoPlaintextPasswords() throws Exception {
        Path source = Path.of("TestDB.db");
        assertTrue(Files.exists(source), "В репозитории должен находиться файл TestDB.db");

        Path output = Path.of("target", "migrated-TestDB.db");
        Files.createDirectories(output.getParent());
        Files.copy(source, output, StandardCopyOption.REPLACE_EXISTING);

        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + output)) {
            UsersDB usersDB = new UsersDB(connection);
            usersDB.migrateLegacyPasswords();

            int userCount = 0;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT password FROM Users")) {
                while (rs.next()) {
                    userCount++;
                    String storedPassword = rs.getString("password");
                    assertNotNull(storedPassword);
                    assertTrue(storedPassword.startsWith("pbkdf2-sha256$"),
                            "В базе не должно оставаться паролей в открытом виде");
                }
            }
            assertTrue(userCount > 0, "Тестовая база должна содержать хотя бы одну запись пользователя");
        }
    }
}