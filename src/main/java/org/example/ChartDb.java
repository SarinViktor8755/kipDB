package org.example;

import org.json.JSONArray;
import org.json.JSONObject;
import java.sql.*;

/** Отдельный упорядоченный список приборов во вкладке «График». */
public final class ChartDb {
    private ChartDb() {}
    public static void init() throws SQLException {
        try (Connection c=Db.openConnection(); Statement s=c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS chart_devices (device_id INTEGER PRIMARY KEY, added_at TEXT NOT NULL DEFAULT (datetime('now')), sort_order INTEGER NOT NULL DEFAULT 0, FOREIGN KEY(device_id) REFERENCES devices(id))");
            s.execute("CREATE INDEX IF NOT EXISTS idx_chart_devices_order ON chart_devices(sort_order, added_at)");
        }
    }
    /** Идентификаторы приборов, включённых во вкладку «График». */
    public static java.util.Set<Long> getDeviceIds() throws SQLException {
        java.util.Set<Long> ids = new java.util.HashSet<>();
        try (Connection c = Db.openConnection();
             PreparedStatement p = c.prepareStatement("SELECT device_id FROM chart_devices" );
             ResultSet r = p.executeQuery()) {
            while (r.next()) ids.add(r.getLong(1));
        }
        return ids;
    }

    public static JSONArray list() throws SQLException { return query(null,false); }
    public static JSONArray search(String q) throws SQLException { return query(q,true); }
    private static JSONArray query(String q, boolean search) throws SQLException {
        JSONArray out=new JSONArray();
        String term=q==null?"":q.trim().toLowerCase();
        boolean numeric=term.matches("\\d+");
        String otherFields = "lower(coalesce(d.name,'')||' '||coalesce(d.location,'')||' '||" +
                "coalesce(json_extract(CASE WHEN json_valid(d.details_json) THEN d.details_json ELSE '{}' END,'$.sensorType'),'')||' '||" +
                "coalesce(json_extract(CASE WHEN json_valid(d.details_json) THEN d.details_json ELSE '{}' END,'$.unit'),'')||' '||" +
                "coalesce(json_extract(CASE WHEN json_valid(d.details_json) THEN d.details_json ELSE '{}' END,'$.category'),'')||' '||" +
                "coalesce(json_extract(CASE WHEN json_valid(d.details_json) THEN d.details_json ELSE '{}' END,'$.groupName'),'')||' '||" +
                "coalesce(json_extract(CASE WHEN json_valid(d.details_json) THEN d.details_json ELSE '{}' END,'$.positionName'),'')||' '||" +
                "coalesce(json_extract(CASE WHEN json_valid(d.details_json) THEN d.details_json ELSE '{}' END,'$.redLine'),'')||' '||" +
                "coalesce(b.description,'')||' '||coalesce(b.equipment,''))";
        String serial="lower(trim(coalesce(d.serial_number,'')))";
        String sql="SELECT d.id,d.serial_number,d.name,d.location,d.details_json,c.added_at,c.sort_order,"+
                "CASE WHEN c.device_id IS NULL THEN 0 ELSE 1 END in_chart FROM devices d "+
                "LEFT JOIN chart_devices c ON c.device_id=d.id "+
                "LEFT JOIN book_positions b ON b.id=CAST(json_extract(CASE WHEN json_valid(d.details_json) THEN d.details_json ELSE '{}' END,'$.referencePositionId') AS INTEGER) "+
                "WHERE COALESCE(d.is_deleted,0)=0 "+
                (search ? "AND (?='' OR "+(numeric?serial+" LIKE ? OR ":serial+" LIKE ? OR ")+otherFields+" LIKE ?) " : "AND c.device_id IS NOT NULL ")+
                (search ? "ORDER BY CASE WHEN "+serial+" LIKE ? THEN 0 WHEN "+serial+" LIKE ? THEN 1 ELSE 2 END,"+
                        "CASE WHEN "+serial+" LIKE ? THEN length("+serial+") ELSE 0 END,"+
                        "CASE WHEN c.device_id IS NOT NULL THEN 1 ELSE 0 END,d.id DESC LIMIT 60" :
                        "ORDER BY c.sort_order,c.added_at,c.device_id");
        try(Connection c=Db.openConnection();PreparedStatement p=c.prepareStatement(sql)){
            if(search){
                String prefix=term+"%", like="%"+term+"%";
                p.setString(1,term);
                p.setString(2,numeric?prefix:like);
                p.setString(3,like);
                p.setString(4,prefix);
                p.setString(5,like);
                p.setString(6,prefix);
            }
            try(ResultSet r=p.executeQuery()){while(r.next()){
                JSONObject o=new JSONObject().put("id",r.getLong("id")).put("serialNumber",n(r.getString("serial_number"))).put("name",n(r.getString("name"))).put("location",n(r.getString("location"))).put("addedAt",n(r.getString("added_at"))).put("sortOrder",r.getInt("sort_order")).put("inChart",r.getInt("in_chart")==1);
                try{JSONObject d=new JSONObject(r.getString("details_json")==null?"{}":r.getString("details_json"));o.put("sensorType",d.optString("sensorType","")).put("positionName",d.optString("positionName",d.optString("position",""))).put("groupName",d.optString("groupName", ""));}catch(Exception ignored){}
                out.put(o);
            }}
        }
        return out;
    }
    public static void add(long id)throws SQLException{
        try(Connection c=Db.openConnection()){
            try(PreparedStatement p=c.prepareStatement("SELECT 1 FROM devices WHERE id=? AND COALESCE(is_deleted,0)=0")){p.setLong(1,id);try(ResultSet r=p.executeQuery()){if(!r.next())throw new IllegalArgumentException("Прибор не найден или находится в корзине");}}
            try(PreparedStatement p=c.prepareStatement("INSERT OR IGNORE INTO chart_devices(device_id,added_at,sort_order) VALUES(?,datetime('now'),(SELECT COALESCE(MAX(sort_order),0)+1 FROM chart_devices))")){p.setLong(1,id);p.executeUpdate();}
        }
    }
    public static boolean remove(long id)throws SQLException{try(Connection c=Db.openConnection();PreparedStatement p=c.prepareStatement("DELETE FROM chart_devices WHERE device_id=?")){p.setLong(1,id);return p.executeUpdate()>0;}}
    public static void reorder(JSONArray ids)throws SQLException{
        try(Connection c=Db.openConnection()){c.setAutoCommit(false);try(PreparedStatement p=c.prepareStatement("UPDATE chart_devices SET sort_order=? WHERE device_id=?")){for(int i=0;i<ids.length();i++){p.setInt(1,i+1);p.setLong(2,ids.getLong(i));p.addBatch();}p.executeBatch();c.commit();}catch(Exception e){c.rollback();if(e instanceof SQLException se)throw se;throw new SQLException(e);}}
    }
    private static String n(String s){return s==null?"":s;}
}
