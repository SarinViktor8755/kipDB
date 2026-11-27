package org.example;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.Base64;

/** Полный JSON-снимок SQLite: таблицы, значения, идентификаторы и связи. */
public final class BackupManager {
    private static final String FORMAT = "kip-manager-backup";
    private BackupManager() {}

    public static JSONObject exportAll() throws SQLException, IOException {
        JSONObject root = new JSONObject().put("format", FORMAT).put("version", 1)
                .put("createdAt", java.time.Instant.now().toString());
        JSONObject db = new JSONObject();
        JSONArray tables = new JSONArray();
        try (Connection c = Db.openConnection(); Statement s = c.createStatement()) {
            s.execute("PRAGMA foreign_keys=ON");
            List<String> names = new ArrayList<>();
            try (ResultSet rs = s.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")) {
                while (rs.next()) names.add(rs.getString(1));
            }
            for (String table : names) {
                JSONObject t = new JSONObject().put("name", table);
                JSONArray cols = new JSONArray(), rows = new JSONArray();
                try (Statement q = c.createStatement(); ResultSet cr = q.executeQuery("PRAGMA table_info(\"" + table.replace("\"", "\"\"") + "\")")) {
                    while (cr.next()) cols.put(cr.getString("name"));
                }
                try (Statement q = c.createStatement(); ResultSet rs = q.executeQuery("SELECT * FROM \"" + table.replace("\"", "\"\"") + "\"")) {
                    ResultSetMetaData md = rs.getMetaData();
                    while (rs.next()) {
                        JSONObject row = new JSONObject();
                        for (int i=1;i<=md.getColumnCount();i++) {
                            Object v=rs.getObject(i);
                            if (v instanceof byte[] b) row.put(md.getColumnName(i), new JSONObject().put("$blob", Base64.getEncoder().encodeToString(b)));
                            else row.put(md.getColumnName(i), v == null ? JSONObject.NULL : v);
                        }
                        rows.put(row);
                    }
                }
                t.put("columns", cols).put("rows", rows); tables.put(t);
            }
        }
        db.put("tables", tables); root.put("database", db);
        JSONArray files = new JSONArray(); Path photos = Paths.get("photos").toAbsolutePath().normalize();
        if (Files.isDirectory(photos)) try (var stream=Files.walk(photos)) {
            for (Path p : stream.filter(Files::isRegularFile).toList()) {
                files.put(new JSONObject().put("path", photos.relativize(p).toString().replace('\\','/'))
                        .put("data", Base64.getEncoder().encodeToString(Files.readAllBytes(p))));
            }
        }
        root.put("photos", files);
        return root;
    }

    public static void restore(JSONObject root) throws Exception {
        if (!FORMAT.equals(root.optString("format")) || root.optInt("version", -1)!=1)
            throw new IllegalArgumentException("Неподдерживаемый формат JSON-резервной копии");
        JSONArray tables=root.optJSONObject("database") == null ? null : root.getJSONObject("database").optJSONArray("tables");
        if (tables==null) throw new IllegalArgumentException("В файле отсутствует список таблиц");
        JSONArray photoFiles=root.optJSONArray("photos");
        if (photoFiles!=null) for(int i=0;i<photoFiles.length();i++) {
            JSONObject f=photoFiles.getJSONObject(i);
            Path rel=Paths.get(f.getString("path"));
            if(rel.isAbsolute() || rel.normalize().startsWith("..")) throw new IllegalArgumentException("Недопустимый путь фотографии в резервной копии");
            Base64.getDecoder().decode(f.getString("data"));
        }
        Path db=Db.getDatabasePath();
        Path backup=db.resolveSibling(db.getFileName()+".before-json-"+System.currentTimeMillis()+".bak");
        // Сначала переносим WAL в основной файл, чтобы резервная копия включала последние транзакции.
        try (Connection checkpoint=Db.openConnection(); Statement st=checkpoint.createStatement()) { st.execute("PRAGMA wal_checkpoint(FULL)"); }
        if (Files.exists(db)) Files.copy(db,backup,StandardCopyOption.COPY_ATTRIBUTES);
        try (Connection c=Db.openConnection()) {
            try (Statement s=c.createStatement()) { s.execute("PRAGMA foreign_keys=OFF"); }
            c.setAutoCommit(false);
            try {
                Set<String> existing=new HashSet<>();
                try (Statement s=c.createStatement(); ResultSet rs=s.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")) { while(rs.next()) existing.add(rs.getString(1)); }
                Set<String> incoming=new HashSet<>();
                for(int i=0;i<tables.length();i++) incoming.add(tables.getJSONObject(i).getString("name"));
                if(!incoming.equals(existing)) throw new IllegalArgumentException("Состав таблиц файла не совпадает с текущей версией программы");
                try(Statement s=c.createStatement()){ for(String name:existing) s.executeUpdate("DELETE FROM \""+name.replace("\"","\"\"")+"\""); }
                for(int i=0;i<tables.length();i++) {
                    JSONObject t=tables.getJSONObject(i); String name=t.getString("name"); JSONArray cols=t.getJSONArray("columns"), rows=t.getJSONArray("rows");
                    StringJoiner cn=new StringJoiner(","), qm=new StringJoiner(",");
                    for(int j=0;j<cols.length();j++){String col=cols.getString(j);cn.add("\""+col.replace("\"","\"\"")+"\"");qm.add("?");}
                    try(PreparedStatement ps=c.prepareStatement("INSERT INTO \""+name.replace("\"","\"\"")+"\" ("+cn+") VALUES ("+qm+")")){
                        for(int r=0;r<rows.length();r++){
                            JSONObject row=rows.getJSONObject(r);
                            for(int j=0;j<cols.length();j++){
                                Object v=row.opt(cols.getString(j));
                                if(v==null||v==JSONObject.NULL) ps.setNull(j+1,Types.NULL);
                                else if(v instanceof JSONObject blob && blob.has("$blob")) ps.setBytes(j+1,Base64.getDecoder().decode(blob.getString("$blob")));
                                else if(v instanceof Number n) ps.setObject(j+1,n);
                                else ps.setObject(j+1,v.toString());
                            }
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }
                }
                try(Statement s=c.createStatement();ResultSet rs=s.executeQuery("PRAGMA integrity_check")){if(!rs.next()||!"ok".equalsIgnoreCase(rs.getString(1)))throw new SQLException("Проверка целостности БД не пройдена");}
                try(Statement s=c.createStatement();ResultSet rs=s.executeQuery("PRAGMA foreign_key_check")){if(rs.next())throw new SQLException("В резервной копии обнаружены нарушенные связи между таблицами");}
                c.commit();
            } catch(Exception e){c.rollback();throw e;} finally {c.setAutoCommit(true);try(Statement s=c.createStatement()){s.execute("PRAGMA foreign_keys=ON");}}
        }
        // Фотографии восстанавливаются только после успешного восстановления БД.
        Path photos=Paths.get("photos").toAbsolutePath().normalize(); JSONArray files=photoFiles;
        if(files!=null){Files.createDirectories(photos);for(int i=0;i<files.length();i++){
            JSONObject f=files.getJSONObject(i);Path target=photos.resolve(f.getString("path")).normalize();
            if(!target.startsWith(photos))throw new IllegalArgumentException("Недопустимый путь файла фотографии");
            Files.createDirectories(target.getParent());Files.write(target,Base64.getDecoder().decode(f.getString("data")));
        }}
    }
}
