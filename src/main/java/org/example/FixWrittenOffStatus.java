
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.sql.*;

public class FixWrittenOffStatus {

    public static void main(String[] args) {

        // Путь к базе передаётся первым аргументом запуска.
        if (args.length == 0) {
            System.out.println(
                    "Использование: java FixWrittenOffStatus <путь_к_базе.db>"
            );
            return;
        }

        Path dbPath = Paths.get(args[0]).toAbsolutePath();

        if (!Files.exists(dbPath)) {
            System.err.println("База данных не найдена: " + dbPath);
            return;
        }

        String timestamp = LocalDateTime.now().format(
                DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
        );

        Path backupPath = dbPath.resolveSibling(
                dbPath.getFileName() + ".backup_" + timestamp
        );

        String url = "jdbc:sqlite:" + dbPath;

        try (Connection connection = DriverManager.getConnection(url)) {

            // Включаем внешние ключи SQLite.
            try (Statement st = connection.createStatement()) {
                st.execute("PRAGMA foreign_keys = ON");
            }

            // Создаём согласованную резервную копию базы.
            String backupSql = "VACUUM INTO '" +
                    backupPath.toString().replace("'", "''") + "'";

            try (Statement st = connection.createStatement()) {
                st.execute(backupSql);
            }

            System.out.println("Резервная копия: " + backupPath);

            // Считаем приборы, у которых есть операция «Списан».
            String countSql =
                    "SELECT COUNT(DISTINCT device_id) " +
                            "FROM device_movements " +
                            "WHERE event_type = ?";

            int found;

            try (PreparedStatement ps =
                         connection.prepareStatement(countSql)) {

                ps.setString(1, "Списан");

                try (ResultSet rs = ps.executeQuery()) {
                    found = rs.getInt(1);
                }
            }

            System.out.println(
                    "Приборов с операцией «Списан»: " + found
            );

            connection.setAutoCommit(false);

            try {
                String updateSql =
                        "UPDATE device_workflow " +
                                "SET status = ?, updated_at = CURRENT_TIMESTAMP " +
                                "WHERE status IS NULL OR status <> ? " +
                                "AND device_id IN (" +
                                "    SELECT DISTINCT device_id " +
                                "    FROM device_movements " +
                                "    WHERE event_type = ?" +
                                ")";

                int updated;

                try (PreparedStatement ps =
                             connection.prepareStatement(updateSql)) {

                    ps.setString(1, "Списан");
                    ps.setString(2, "Списан");
                    ps.setString(3, "Списан");

                    updated = ps.executeUpdate();
                }

                connection.commit();

                System.out.println(
                        "Исправлено статусов: " + updated
                );

                System.out.println("Готово!");

            } catch (Exception e) {
                connection.rollback();
                throw e;
            }

        } catch (Exception e) {
            System.err.println("Ошибка исправления базы:");
            e.printStackTrace();
        }
    }
}
