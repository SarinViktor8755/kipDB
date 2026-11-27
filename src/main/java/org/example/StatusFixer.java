package org.example;

import java.sql.*;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * Прямое исправление статусов в kip.db.
 *
 * Что делает:
 *   1) Диагностика: показывает реальные значения workflowStatus в devices
 *      и ищет «Списан»/WRITTEN_OFF во всех таблицах.
 *   2) Заменяет «Списан»/WRITTEN_OFF в devices.details_json.workflowStatus
 *      на «Склад» / «КПИ» / «НА позиции» (по правилу).
 *   3) (Опционально) переводит WAREHOUSE/KIP/INSTALLED в русские названия.
 *
 * Запуск:
 *   java -cp kip.jar:sqlite-jdbc-3.46.1.3.jar org.example.StatusFixer
 *   или из IDE: Run 'StatusFixer.main()'
 *
 * ВАЖНО: перед запуском сделайте копию kip.db!
 */
public class StatusFixer {

    // Путь к базе. По умолчанию — kip.db в рабочей папке (как в Db.java).
    private static final Path DB_PATH = Paths.get("kip.db").toAbsolutePath().normalize();
    private static final String DB_URL = "jdbc:sqlite:" + DB_PATH.toString().replace("\\", "/");

    // Варианты «Списан» в данных
    private static final Set<String> WRITTEN_OFF = Set.of(
            "Списан", "СПИСАН", "списан",
            "WRITTEN_OFF", "written_off", "Written_Off"
    );

    // Английские константы -> русские названия
    private static final Map<String, String> LABELS = Map.of(
            "WAREHOUSE", "Склад",
            "KIP",       "КПИ",
            "INSTALLED", "НА позиции"
    );

    // Переключатель: true — перевести ВСЕ английские статусы в русские
    private static final boolean LOCALIZE_ALL = false;

    public static void main(String[] args) throws Exception {
        System.out.println("База: " + DB_PATH);
        if (!DB_PATH.toFile().exists()) {
            System.err.println("Файл kip.db не найден. Запустите из папки с базой или поправьте DB_PATH.");
            return;
        }

        try (Connection c = DriverManager.getConnection(DB_URL)) {
            c.setAutoCommit(false);

            diagnose(c);

            int replaced = replaceWrittenOff(c);
            System.out.println("Заменено 'Списан' -> Склад/КПИ/НА позиции: " + replaced);

            if (LOCALIZE_ALL) {
                int loc = localizeStatuses(c);
                System.out.println("Локализовано WAREHOUSE/KIP/INSTALLED -> рус: " + loc);
            }

            c.commit();
            System.out.println("Готово.");
        }
    }

    // ---------- 1. ДИАГНОСТИКА ----------
    private static void diagnose(Connection c) throws SQLException {
        System.out.println("\n=== workflowStatus в devices ===");
        String sql = "SELECT json_extract(details_json,'$.workflowStatus') AS st, COUNT(*) AS n " +
                "FROM devices GROUP BY st ORDER BY n DESC";
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                System.out.printf("  %-12s : %d%n", rs.getString("st"), rs.getInt("n"));
            }
        }

        System.out.println("\n=== Поиск 'Списан' по таблицам ===");
        // Ищем в текстовых колонках основных таблиц
        String[] tables = {"device_movements", "audit_log", "device_workflow"};
        for (String table : tables) {
            if (!tableExists(c, table)) { System.out.println("  [" + table + "] нет таблицы"); continue; }
            int hits = countContains(c, table, "Списан");
            int hitsEn = countContains(c, table, "WRITTEN_OFF");
            System.out.printf("  [%s] 'Списан'=%d, 'WRITTEN_OFF'=%d%n", table, hits, hitsEn);
        }
    }

    private static boolean tableExists(Connection c, String table) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) { return rs.next(); }
        }
    }

    /** Грубый подсчёт: ищет подстроку во всех TEXT-колонках таблицы через CAST. */
    private static int countContains(Connection c, String table, String needle) throws SQLException {
        int total = 0;
        try (Statement s = c.createStatement();
             ResultSet cols = s.executeQuery("PRAGMA table_info(\"" + table + "\")")) {
            List<String> colNames = new ArrayList<>();
            while (cols.next()) colNames.add(cols.getString("name"));
            for (String col : colNames) {
                String sql = "SELECT COUNT(*) FROM \"" + table + "\" WHERE CAST(\"" + col + "\" AS TEXT) LIKE ?";
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setString(1, "%" + needle + "%");
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) total += rs.getInt(1);
                    }
                }
            }
        }
        return total;
    }

    // ---------- 2. ЗАМЕНА «Списан» ----------
    private static int replaceWrittenOff(Connection c) throws SQLException {
        int changed = 0;
        String select = "SELECT id, details_json FROM devices " +
                "WHERE json_extract(details_json,'$.workflowStatus') IN " +
                "('Списан','СПИСАН','списан','WRITTEN_OFF','written_off','Written_Off')";
        List<long[]> ids = new ArrayList<>();
        List<String> newJson = new ArrayList<>();

        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(select)) {
            while (rs.next()) {
                long id = rs.getLong("id");
                String raw = rs.getString("details_json");
                if (raw == null || raw.isBlank()) continue;
                org.json.JSONObject d;
                try { d = new org.json.JSONObject(raw); } catch (Exception e) { continue; }

                String target = resolveTarget(d);
                d.put("workflowStatus", target);
                if (!"WRITTEN_OFF".equals(target)) d.put("writeOff", "");

                ids.add(new long[]{id});
                newJson.add(d.toString());
            }
        }

        try (PreparedStatement upd = c.prepareStatement(
                "UPDATE devices SET details_json=?, version=version+1 WHERE id=?")) {
            for (int i = 0; i < ids.size(); i++) {
                upd.setString(1, newJson.get(i));
                upd.setLong(2, ids.get(i)[0]);
                upd.addBatch();
            }
            changed = upd.executeBatch().length;
        }

        // Заодно чистим event_type в device_movements, если там «Списан»
        if (tableExists(c, "device_movements")) {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE device_movements SET event_type=? " +
                            "WHERE event_type IN ('Списан','СПИСАН','списан','WRITTEN_OFF','written_off','Written_Off')")) {
                ps.setString(1, "Склад"); // для истории — просто склад
                int n = ps.executeUpdate();
                if (n > 0) System.out.println("device_movements.event_type заменено: " + n);
            }
        }
        return changed;
    }

    /** Правило: есть positionName -> «НА позиции», иначе «Склад». */
    private static String resolveTarget(org.json.JSONObject d) {
        String pos = d.optString("positionName", "").trim();
        return pos.isEmpty() ? "Склад" : "НА позиции";
    }

    // ---------- 3. ЛОКАЛИЗАЦИЯ ----------
    private static int localizeStatuses(Connection c) throws SQLException {
        int changed = 0;
        String select = "SELECT id, details_json FROM devices " +
                "WHERE json_extract(details_json,'$.workflowStatus') IN ('WAREHOUSE','KIP','INSTALLED')";
        List<long[]> ids = new ArrayList<>();
        List<String> newJson = new ArrayList<>();

        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(select)) {
            while (rs.next()) {
                long id = rs.getLong("id");
                String raw = rs.getString("details_json");
                if (raw == null || raw.isBlank()) continue;
                org.json.JSONObject d;
                try { d = new org.json.JSONObject(raw); } catch (Exception e) { continue; }
                String st = d.optString("workflowStatus", "");
                String label = LABELS.get(st);
                if (label == null) continue;
                d.put("workflowStatus", label);
                ids.add(new long[]{id});
                newJson.add(d.toString());
            }
        }

        try (PreparedStatement upd = c.prepareStatement(
                "UPDATE devices SET details_json=?, version=version+1 WHERE id=?")) {
            for (int i = 0; i < ids.size(); i++) {
                upd.setString(1, newJson.get(i));
                upd.setLong(2, ids.get(i)[0]);
                upd.addBatch();
            }
            changed = upd.executeBatch().length;
        }
        return changed;
    }
}
