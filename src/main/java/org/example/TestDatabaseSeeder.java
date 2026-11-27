package org.example;

import java.sql.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Добавляет тестовые данные в текущую рабочую БД приложения:
 * 3000 приборов, 2200 перемещений и 4000 записей журнала.
 * Существующие приборы, позиции, перемещения и журнал не очищаются.
 * Новые тестовые события формируются только для добавленных этим запуском приборов.
 * Перед запуском рекомендуется сделать резервную копию kip.db.
 */
public final class TestDatabaseSeeder {
    private static final int EXPECTED_DEVICES = 3000;
    private static final int MOVEMENTS_COUNT = 2200;
    private static final int AUDIT_COUNT = 4000;
    private static final String TEST_USER = "test-generator";
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Random RANDOM = new Random();
    private static long firstGeneratedDeviceId;

    private TestDatabaseSeeder() {}

    public static void main(String[] args) {
        try {
            seed();
        } catch (Exception e) {
            System.err.println("Ошибка заполнения тестовой БД: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    public static void seed() throws Exception {
        System.out.println("Основная база данных: " + Db.getDatabasePath());
        System.out.println("ВНИМАНИЕ: тестовые записи будут добавлены в эту БД, существующие данные сохраняются.");
        Db.init();
        WorkflowDb.init();
        PositionDirectory.init();

        long devicesBefore = count("devices");
        long movementsBefore = count("device_movements");
        long auditBefore = count("audit_log");
        firstGeneratedDeviceId = maxId("devices") + 1;

        // Генератор добавляет приборы, не удаляя существующие записи.
        GenerateTestDevices.main(new String[0]);
        long generatedDevices = count("devices") - devicesBefore;
        if (generatedDevices != EXPECTED_DEVICES) {
            throw new IllegalStateException("Ожидалось добавить " + EXPECTED_DEVICES
                    + " приборов, добавлено: " + generatedDevices
                    + ". Проверьте вывод GenerateTestDevices выше.");
        }

        prepareWorkflowStatuses();

        try (Connection c = Db.openConnection()) {
            c.setAutoCommit(false);
            try {
                insertMovements(c);
                insertAudit(c);
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }

        verifyResult(devicesBefore, movementsBefore, auditBefore);
    }

    private static long count(String table) throws SQLException {
        try (Connection c = Db.openConnection()) { return count(c, table); }
    }

    private static long maxId(String table) throws SQLException {
        try (Connection c = Db.openConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(id),0) FROM " + table)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    private static long count(Connection c, String table) throws SQLException {
        // Имя таблицы задаётся только константами внутри этого класса.
        try (Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return r.next() ? r.getLong(1) : 0;
        }
    }

    /** WorkflowDb уже создал группы, позиции и привязки на основании groupName/positionName. */
    private record WorkflowRow(long id, Long positionId) {}

    private static void prepareWorkflowStatuses() throws SQLException {
        List<WorkflowRow> rows = new ArrayList<>();
        try (Connection c = Db.openConnection();
             Statement s = c.createStatement();
             ResultSet r = s.executeQuery(
                     "SELECT d.id, w.position_id FROM devices d "
                             + "JOIN device_workflow w ON w.device_id=d.id "
                             + "WHERE d.id >= " + firstGeneratedDeviceId + " ORDER BY d.id")) {
            while (r.next()) {
                Object raw = r.getObject("position_id");
                rows.add(new WorkflowRow(r.getLong("id"),
                        raw == null ? null : ((Number) raw).longValue()));
            }
        }

        try (Connection c = Db.openConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement workflow = c.prepareStatement(
                    "UPDATE device_workflow SET status=?, position_id=?, updated_at=? WHERE device_id=?");
                 PreparedStatement device = c.prepareStatement(
                    "UPDATE devices SET location=?, version=version+1 WHERE id=?")) {
                int index = 0;
                for (WorkflowRow row : rows) {
                    boolean installed = index++ < 2400 && row.positionId() != null;
                    workflow.setString(1, installed ? "INSTALLED" : "WAREHOUSE");
                    if (installed) workflow.setLong(2, row.positionId());
                    else workflow.setNull(2, Types.INTEGER);
                    workflow.setString(3, LocalDateTime.now().format(TS));
                    workflow.setLong(4, row.id());
                    workflow.addBatch();

                    if (!installed) {
                        device.setString(1, "Склад КИП");
                        device.setLong(2, row.id());
                        device.addBatch();
                    }
                    if (index % 500 == 0) {
                        workflow.executeBatch();
                        device.executeBatch();
                    }
                }
                workflow.executeBatch();
                device.executeBatch();
                c.commit();
            } catch (Exception e) {
                c.rollback();
                if (e instanceof SQLException se) throw se;
                throw new SQLException("Не удалось подготовить статусы приборов", e);
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    private record DeviceRow(long id, String serial, String name, String location) {}

    private static List<DeviceRow> loadDevices(Connection c) throws SQLException {
        List<DeviceRow> result = new ArrayList<>();
        try (Statement s = c.createStatement();
             ResultSet r = s.executeQuery(
                     "SELECT id,serial_number,name,location FROM devices "
                             + "WHERE COALESCE(is_deleted,0)=0 AND id >= " + firstGeneratedDeviceId + " ORDER BY id")) {
            while (r.next()) result.add(new DeviceRow(
                    r.getLong("id"), r.getString("serial_number"),
                    r.getString("name"), r.getString("location")));
        }
        return result;
    }

    private static void insertMovements(Connection c) throws SQLException {
        List<DeviceRow> devices = loadDevices(c);
        String[] types = {"Установлен", "Снят с позиции", "Передан на поверку",
                "Возвращён с поверки", "Перемещён", "Передан на склад КИП"};
        String[] places = {"Склад КИП", "Цех №1", "Цех №2", "Котельный цех",
                "Насосная", "Химический цех", "Щитовая"};
        String sql = "INSERT INTO device_movements"
                + "(device_id,event_date,event_type,from_place,to_place,note,created_by,created_at,batch_id)"
                + " VALUES(?,?,?,?,?,?,?,?,NULL)";
        LocalDate today = LocalDate.now();
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < MOVEMENTS_COUNT; i++) {
                DeviceRow d = devices.get(RANDOM.nextInt(devices.size()));
                String type = types[RANDOM.nextInt(types.length)];
                String from = places[RANDOM.nextInt(places.length)];
                String to = places[RANDOM.nextInt(places.length)];
                if (from.equals(to)) to = places[(java.util.Arrays.asList(places).indexOf(to) + 1) % places.length];
                LocalDate eventDate = today.minusDays(RANDOM.nextInt(730));
                p.setLong(1, d.id());
                p.setString(2, eventDate.toString());
                p.setString(3, type);
                p.setString(4, from);
                p.setString(5, to);
                p.setString(6, "Тестовая запись перемещения прибора " + d.serial());
                p.setString(7, TEST_USER);
                p.setString(8, LocalDateTime.now().minusDays(RANDOM.nextInt(730))
                        .format(TS));
                p.addBatch();
                if ((i + 1) % 500 == 0) p.executeBatch();
            }
            p.executeBatch();
        }
    }

    private static void insertAudit(Connection c) throws SQLException {
        List<DeviceRow> devices = loadDevices(c);
        String sql = "INSERT INTO audit_log"
                + "(device_id,document_id,entity_name,entity_number,changed_at,changed_by,action,details)"
                + " VALUES(?,NULL,?,?,?,?,?,?)";
        String[] actions = {"CREATE", "UPDATE", "MOVEMENT", "VERIFICATION", "WORKFLOW"};
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < AUDIT_COUNT; i++) {
                DeviceRow d = devices.get(RANDOM.nextInt(devices.size()));
                p.setLong(1, d.id());
                p.setString(2, d.name());
                p.setString(3, d.serial());
                p.setString(4, LocalDateTime.now().minusMinutes(RANDOM.nextInt(100000))
                        .format(TS));
                p.setString(5, TEST_USER);
                p.setString(6, actions[RANDOM.nextInt(actions.length)]);
                p.setString(7, "Тестовая запись журнала для прибора " + d.serial());
                p.addBatch();
                if ((i + 1) % 500 == 0) p.executeBatch();
            }
            p.executeBatch();
        }
    }

    private static void verifyResult(long devicesBefore, long movementsBefore, long auditBefore) throws SQLException {
        long devicesAdded = count("devices") - devicesBefore;
        long movementsAdded = count("device_movements") - movementsBefore;
        long auditAdded = count("audit_log") - auditBefore;
        System.out.println();
        System.out.println("========== РЕЗУЛЬТАТ ==========");
        System.out.println("Добавлено приборов:        " + devicesAdded);
        System.out.println("Добавлено перемещений:     " + movementsAdded);
        System.out.println("Добавлено записей журнала: " + auditAdded);
        System.out.println("Всего приборов в БД:       " + count("devices"));
        System.out.println("Всего перемещений в БД:    " + count("device_movements"));
        System.out.println("Всего записей журнала:     " + count("audit_log"));
        System.out.println("Групп:                     " + count("kip_groups"));
        System.out.println("Позиций:                   " + count("kip_positions"));
        System.out.println("Связей workflow:           " + count("device_workflow"));
        System.out.println("================================");
        if (devicesAdded != EXPECTED_DEVICES || movementsAdded != MOVEMENTS_COUNT || auditAdded != AUDIT_COUNT) {
            throw new IllegalStateException("Количество добавленных записей не совпало с заданными значениями.");
        }
    }
}
