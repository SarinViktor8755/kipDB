package org.example;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Добавляет в текущую основную БД 1 000 000 перемещений и
 * 1 000 000 записей журнала. Существующие данные не удаляются.
 * Каждый запуск добавляет новую порцию записей.
 */
public final class MillionEventsGenerator {
    private static final int ROWS_PER_TABLE = 1_000_000;
    private static final int BATCH_SIZE = 1_000;
    private static final int COMMIT_SIZE = 10_000;
    private static final String CREATED_BY = "million-test-generator";
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Random RANDOM = new Random();

    private static final String[] MOVEMENT_TYPES = {
            "Установлен", "Снят с позиции", "Передан на поверку",
            "Возвращён с поверки", "Перемещён", "Передан на склад КИП"
    };
    private static final String[] PLACES = {
            "Склад КИП", "Цех №1", "Цех №2", "Котельный цех",
            "Насосная", "Химический цех", "Щитовая", "Участок подготовки воды",
            "Компрессорная", "Электрощитовая"
    };
    private static final String[] ACTIONS = {
            "CREATE", "UPDATE", "MOVEMENT", "VERIFICATION", "WORKFLOW",
            "Изменение параметров", "Изменение местоположения", "Тестовое событие"
    };

    private MillionEventsGenerator() { }

    public static void main(String[] args) {
        try {
            generate();
        } catch (Exception e) {
            System.err.println("Ошибка генерации миллиона событий: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    public static void generate() throws SQLException {
        System.out.println("Основная база данных: " + Db.getDatabasePath());
        System.out.println("Будет добавлено: 1 000 000 перемещений и 1 000 000 записей журнала.");
        System.out.println("Существующие записи не удаляются. Повторный запуск добавит ещё 2 000 000 записей.");

        Db.init();
        long movementsBefore;
        long auditBefore;
        List<Device> devices;
        try (Connection c = Db.openConnection()) {
            c.setAutoCommit(true);
            movementsBefore = count(c, "device_movements");
            auditBefore = count(c, "audit_log");
            devices = loadDevices(c);
        }
        if (devices.isEmpty()) {
            throw new IllegalStateException("В базе нет приборов. Сначала добавьте хотя бы один прибор.");
        }

        System.out.println("Приборов для привязки событий: " + devices.size());
        System.out.println("Начинаю генерацию перемещений...");
        insertMovements(devices);
        System.out.println("Начинаю генерацию записей журнала...");
        insertAudit(devices);

        try (Connection c = Db.openConnection()) {
            long movementsAdded = count(c, "device_movements") - movementsBefore;
            long auditAdded = count(c, "audit_log") - auditBefore;
            System.out.println("\n========== РЕЗУЛЬТАТ ==========");
            System.out.println("Добавлено перемещений:     " + movementsAdded);
            System.out.println("Добавлено записей журнала: " + auditAdded);
            System.out.println("Всего перемещений в БД:    " + count(c, "device_movements"));
            System.out.println("Всего записей журнала:     " + count(c, "audit_log"));
            System.out.println("================================");
            if (movementsAdded != ROWS_PER_TABLE || auditAdded != ROWS_PER_TABLE) {
                throw new IllegalStateException("Фактическое количество добавленных строк не совпало с заданным.");
            }
        }
        System.out.println("Генерация завершена успешно.");
    }

    private static List<Device> loadDevices(Connection c) throws SQLException {
        List<Device> result = new ArrayList<>();
        String sql = "SELECT id, serial_number, name FROM devices "
                + "WHERE COALESCE(is_deleted,0)=0 ORDER BY id";
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            while (r.next()) {
                result.add(new Device(r.getLong("id"),
                        nullToEmpty(r.getString("serial_number")),
                        nullToEmpty(r.getString("name"))));
            }
        }
        return result;
    }

    private static void insertMovements(List<Device> devices) throws SQLException {
        String sql = "INSERT INTO device_movements "
                + "(device_id,event_date,event_type,from_place,to_place,note,created_by,created_at,batch_id) "
                + "VALUES(?,?,?,?,?,?,?,?,NULL)";
        LocalDate today = LocalDate.now();
        try (Connection c = Db.openConnection(); PreparedStatement p = c.prepareStatement(sql)) {
            c.setAutoCommit(false);
            int pending = 0;
            for (int i = 1; i <= ROWS_PER_TABLE; i++) {
                Device d = devices.get(RANDOM.nextInt(devices.size()));
                String from = PLACES[RANDOM.nextInt(PLACES.length)];
                String to = PLACES[RANDOM.nextInt(PLACES.length - 1)];
                if (to.equals(from)) to = PLACES[PLACES.length - 1];
                LocalDate eventDate = today.minusDays(RANDOM.nextInt(3650));

                p.setLong(1, d.id());
                p.setString(2, eventDate.toString());
                p.setString(3, MOVEMENT_TYPES[RANDOM.nextInt(MOVEMENT_TYPES.length)]);
                p.setString(4, from);
                p.setString(5, to);
                p.setString(6, "Массовая тестовая запись перемещения; прибор " + d.serial());
                p.setString(7, CREATED_BY);
                p.setString(8, LocalDateTime.now().minusDays(RANDOM.nextInt(3650))
                        .format(TS));
                p.addBatch();
                pending++;

                if (pending == BATCH_SIZE) {
                    p.executeBatch();
                    pending = 0;
                }
                if (i % COMMIT_SIZE == 0) {
                    if (pending > 0) { p.executeBatch(); pending = 0; }
                    c.commit();
                    printProgress("Перемещения", i);
                }
            }
            if (pending > 0) p.executeBatch();
            c.commit();
        }
    }

    private static void insertAudit(List<Device> devices) throws SQLException {
        String sql = "INSERT INTO audit_log "
                + "(device_id,document_id,entity_name,entity_number,changed_at,changed_by,action,details) "
                + "VALUES(?,NULL,?,?,?,?,?,?)";
        try (Connection c = Db.openConnection(); PreparedStatement p = c.prepareStatement(sql)) {
            c.setAutoCommit(false);
            int pending = 0;
            for (int i = 1; i <= ROWS_PER_TABLE; i++) {
                Device d = devices.get(RANDOM.nextInt(devices.size()));
                p.setLong(1, d.id());
                p.setString(2, d.name());
                p.setString(3, d.serial());
                p.setString(4, LocalDateTime.now().minusMinutes(RANDOM.nextInt(5_000_000))
                        .format(TS));
                p.setString(5, CREATED_BY);
                p.setString(6, ACTIONS[RANDOM.nextInt(ACTIONS.length)]);
                p.setString(7, "Массовая тестовая запись журнала для прибора " + d.serial());
                p.addBatch();
                pending++;

                if (pending == BATCH_SIZE) {
                    p.executeBatch();
                    pending = 0;
                }
                if (i % COMMIT_SIZE == 0) {
                    if (pending > 0) { p.executeBatch(); pending = 0; }
                    c.commit();
                    printProgress("Журнал", i);
                }
            }
            if (pending > 0) p.executeBatch();
            c.commit();
        }
    }

    private static void printProgress(String label, int done) {
        System.out.printf("%s: %,d / %,d (%.0f%%)%n", label, done,
                ROWS_PER_TABLE, done * 100.0 / ROWS_PER_TABLE);
    }

    private static long count(Connection c, String table) throws SQLException {
        // Названия таблиц здесь фиксированные, пользовательский ввод в SQL не попадает.
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return r.next() ? r.getLong(1) : 0;
        }
    }

    private static String nullToEmpty(String value) { return value == null ? "" : value; }

    private record Device(long id, String serial, String name) { }
}
