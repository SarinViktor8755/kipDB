package org.example;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.json.JSONArray;
import org.json.JSONObject;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import java.util.TreeMap;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.time.LocalDate;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import java.util.concurrent.Semaphore;

public class ApiHandler implements HttpHandler {

    private static final Semaphore DOCUMENT_GENERATION = new Semaphore(1, true);
    private static final String AUTH_COOKIE = "KIPAUTH";
    private static final long AUTH_TTL_SECONDS = 12L * 60 * 60;
    private static final long AUTH_TTL_MS = AUTH_TTL_SECONDS * 1000L;
    private static final ThreadLocal<AuthSession> CURRENT_SESSION = new ThreadLocal<>();
    // Ключ хранится рядом с приложением, поэтому подпись cookie остаётся действительной после перезапуска.
    private static final byte[] AUTH_SECRET = loadAuthSecret();
    private static final Base64.Encoder B64_URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DECODER = Base64.getUrlDecoder();

    private static final class AuthSession {
        final long userId; final String login; final String name; final String role; final long expiresAt;
        AuthSession(long userId, String login, String name, String role, long expiresAt) {
            this.userId=userId; this.login=login; this.name=name; this.role=role; this.expiresAt=expiresAt;
        }
        JSONObject json() { return new JSONObject().put("id", userId).put("login", login).put("name", name).put("role", role); }
    }

    private static byte[] loadAuthSecret() {
        Path file = Paths.get("auth.secret").toAbsolutePath();
        try {
            if (!Files.exists(file)) {
                byte[] generated = new byte[32];
                new SecureRandom().nextBytes(generated);
                try { Files.write(file, generated, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE); }
                catch (java.nio.file.FileAlreadyExistsException race) { /* другой экземпляр уже создал ключ */ }
            }
            byte[] key = Files.readAllBytes(file);
            if (key.length < 32) throw new IllegalStateException("Файл auth.secret должен содержать не менее 32 байт");
            return key;
        } catch (IOException e) {
            throw new ExceptionInInitializerError("Не удалось прочитать или создать auth.secret: " + e.getMessage());
        }
    }

    private static byte[] sign(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(AUTH_SECRET, "HmacSHA256"));
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) { throw new IllegalStateException("Не удалось подписать cookie авторизации", e); }
    }

    private static String createAuthToken(AuthSession session) {
        JSONObject payload = session.json().put("exp", session.expiresAt / 1000L);
        String encoded = B64_URL_ENCODER.encodeToString(payload.toString().getBytes(StandardCharsets.UTF_8));
        return encoded + "." + B64_URL_ENCODER.encodeToString(sign(encoded));
    }

    private static String currentUserName() {
        AuthSession s = CURRENT_SESSION.get(); return s == null ? "unknown" : s.name;
    }

    private static AuthSession findSession(HttpExchange ex) throws SQLException {
        String cookie = ex.getRequestHeaders().getFirst("Cookie");
        if (cookie == null) return null;
        String token = null;
        for (String item : cookie.split(";")) {
            String[] kv = item.trim().split("=", 2);
            if (kv.length == 2 && kv[0].equals(AUTH_COOKIE)) { token = kv[1]; break; }
        }
        if (token == null) return null;
        try {
            String[] parts = token.split("\\.", 2);
            if (parts.length != 2) return null;
            byte[] suppliedSignature = B64_URL_DECODER.decode(parts[1]);
            if (!MessageDigest.isEqual(sign(parts[0]), suppliedSignature)) return null;
            JSONObject payload = new JSONObject(new String(B64_URL_DECODER.decode(parts[0]), StandardCharsets.UTF_8));
            long userId = payload.getLong("id");
            long expiresAt = payload.getLong("exp") * 1000L;
            if (expiresAt <= System.currentTimeMillis()) return null;
            String login = payload.getString("login");
            String name = payload.getString("name");
            String role = payload.getString("role");
            if (userId == 0 && "guest".equals(role) && "guest".equalsIgnoreCase(login))
                return new AuthSession(0, login, name, role, expiresAt);
            // Удалённые учётные записи и изменённые роли немедленно перестают авторизовываться.
            JSONObject current = Db.findUserById(userId);
            if (current == null || !current.optString("login", "").equalsIgnoreCase(login)
                    || !current.optString("role", "").equals(role)) return null;
            return new AuthSession(userId, current.getString("login"), current.getString("name"), current.getString("role"), expiresAt);
        } catch (IllegalArgumentException | org.json.JSONException e) {
            return null;
        }
    }

    private static void setSessionCookie(HttpExchange ex, AuthSession session) {
        String expires = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(session.expiresAt).atZone(ZoneOffset.UTC));
        ex.getResponseHeaders().add("Set-Cookie", AUTH_COOKIE + "=" + createAuthToken(session)
                + "; Path=/; Max-Age=" + AUTH_TTL_SECONDS + "; Expires=" + expires + "; HttpOnly; SameSite=Lax");
    }
    private static void clearSessionCookie(HttpExchange ex) {
        ex.getResponseHeaders().add("Set-Cookie", AUTH_COOKIE + "=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax");
    }

    private static final long MAX_PHOTO_BYTES = 20L * 1024 * 1024;
    private static final long TARGET_PHOTO_BYTES = 1_500_000;
    private static final int  PHOTO_MAX_SIDE = 1600;
    private static final int  THUMB_MAX_SIDE = 160;

    private static final Path PHOTOS_DIR = Paths.get("photos").toAbsolutePath();

    static {
        ImageIO.setUseCache(false);
    }

    @Override
    public void handle(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();

        try {
            // Публичные методы авторизации: список пользователей, вход, выход и проверка сессии.
            if (path.equals("/api/auth/users") && "GET".equals(method)) {
                sendJson(ex, 200, Db.getUsersPublic()); return;
            }
            if (path.equals("/api/auth/me") && "GET".equals(method)) {
                AuthSession existing = findSession(ex);
                sendJson(ex, 200, existing == null ? new JSONObject().put("authenticated", false)
                        : new JSONObject().put("authenticated", true).put("user", existing.json()));
                return;
            }
            if (path.equals("/api/auth/login") && "POST".equals(method)) {
                JSONObject body = readJson(ex);
                String login = body.optString("login", "").trim();
                String password = body.optString("password", "");
                AuthSession session;
                if ("guest".equalsIgnoreCase(login) || "Гость".equalsIgnoreCase(login)) {
                    session = new AuthSession(0, "guest", "Гость", "guest",
                            System.currentTimeMillis() + AUTH_TTL_MS);
                } else {
                    JSONObject account = Db.findUserForLogin(login);
                    if (account == null || !AuthUtil.verify(password, account.optString("passwordHash", ""))) {
                        sendJson(ex, 401, new JSONObject().put("error", "Неверный пользователь или пароль")); return;
                    }
                    session = new AuthSession(account.getLong("id"), account.getString("login"), account.getString("name"), account.getString("role"),
                            System.currentTimeMillis() + AUTH_TTL_MS);
                }
                setSessionCookie(ex, session);
                sendJson(ex, 200, new JSONObject().put("authenticated", true).put("user", session.json())); return;
            }
            if (path.equals("/api/auth/logout") && "POST".equals(method)) {
                clearSessionCookie(ex); sendJson(ex, 200, new JSONObject().put("status", "ok")); return;
            }

            AuthSession session = findSession(ex);
            if (session == null) { sendJson(ex, 401, new JSONObject().put("error", "Требуется вход в систему")); return; }
            CURRENT_SESSION.set(session);
            if ("guest".equals(session.role) && !"GET".equals(method) && !"HEAD".equals(method)) {
                sendJson(ex, 403, new JSONObject().put("error", "Гость может только просматривать данные")); return;
            }

            // Отдельный список приборов для вкладки «График».
            if (path.equals("/api/chart")) { if (!"GET".equals(method)) { methodNotAllowed(ex); return; } sendJson(ex,200,ChartDb.list()); return; }
            if (path.equals("/api/chart/search")) {
                if (!"GET".equals(method)) { methodNotAllowed(ex); return; }
                String q="", query=ex.getRequestURI().getRawQuery();
                if(query!=null) for(String part:query.split("&")){int eq=part.indexOf('=');if(eq>=0&&"q".equals(part.substring(0,eq)))q=URLDecoder.decode(part.substring(eq+1),StandardCharsets.UTF_8);}
                sendJson(ex,200,ChartDb.search(q)); return;
            }
            if (path.equals("/api/chart/order")) { if (!"PUT".equals(method)) { methodNotAllowed(ex); return; } JSONArray ids=readJson(ex).optJSONArray("ids"); if(ids==null){sendJson(ex,400,new JSONObject().put("error","Не передан порядок приборов"));return;} ChartDb.reorder(ids);sendJson(ex,200,new JSONObject().put("status","ok"));return; }
            if (path.matches("/api/chart/[0-9]+")) { long id=Long.parseLong(path.substring("/api/chart/".length())); if("POST".equals(method)){ChartDb.add(id);sendJson(ex,201,new JSONObject().put("added",true));}else if("DELETE".equals(method))sendJson(ex,200,new JSONObject().put("removed",ChartDb.remove(id)));else methodNotAllowed(ex);return; }
            // Справочник позиций из Книга1 хранится в таблице основной базы kip.db.
            if (path.equals("/api/reference-positions")) {
                if ("GET".equals(method)) sendJson(ex, 200, PositionDirectory.list());
                else methodNotAllowed(ex);
                return;
            }
            if (path.matches("/api/reference-positions/[0-9]+")) {
                long positionId = Long.parseLong(path.substring("/api/reference-positions/".length()));
                if ("DELETE".equals(method)) {
                    if (PositionDirectory.delete(positionId)) sendJson(ex, 200, new JSONObject().put("deleted", true));
                    else sendJson(ex, 404, new JSONObject().put("error", "Позиция не найдена"));
                    return;
                }
                if (!"PUT".equals(method)) { methodNotAllowed(ex); return; }
                JSONObject body = readJson(ex);
                try {
                    JSONObject updated = PositionDirectory.update(positionId,
                            body.optString("position", ""), body.optString("description", ""), body.optString("equipment", ""));
                    if (updated == null) sendJson(ex, 404, new JSONObject().put("error", "Позиция не найдена"));
                    else sendJson(ex, 200, updated);
                } catch (IllegalArgumentException e) {
                    sendJson(ex, 400, new JSONObject().put("error", e.getMessage()));
                } catch (SQLException e) {
                    if (e.getMessage() != null && e.getMessage().toLowerCase().contains("unique"))
                        sendJson(ex, 409, new JSONObject().put("error", "Такая позиция уже существует"));
                    else throw e;
                }
                return;
            }

            if (path.equals("/api/users") || path.startsWith("/api/users/")) {
                if (!"admin".equals(session.role)) { sendJson(ex, 403, new JSONObject().put("error", "Только администратор может управлять пользователями")); return; }
                if (path.equals("/api/users") && "GET".equals(method)) { sendJson(ex, 200, Db.getUsersPublic()); return; }
                if (path.equals("/api/users") && "POST".equals(method)) {
                    JSONObject b = readJson(ex);
                    String name = b.optString("name", "").trim();
                    String password = b.optString("password", "");
                    if (name.isEmpty() || name.length() > 100) { sendJson(ex, 400, new JSONObject().put("error", "Укажите имя пользователя (до 100 символов)")); return; }
                    if (password.length() < 4) { sendJson(ex, 400, new JSONObject().put("error", "Пароль должен содержать не менее 4 символов")); return; }
                    if (name.equalsIgnoreCase("guest") || name.equalsIgnoreCase("гость")) { sendJson(ex, 400, new JSONObject().put("error", "Это имя зарезервировано системой")); return; }
                    try {
                        long id = Db.createUser(name, password, currentUserName());
                        sendJson(ex, 201, new JSONObject().put("id", id).put("name", name).put("role", "operator"));
                    } catch (SQLException e) {
                        if (e.getMessage() != null && e.getMessage().toLowerCase().contains("unique"))
                            sendJson(ex, 409, new JSONObject().put("error", "Пользователь с таким именем уже существует"));
                        else throw e;
                    }
                    return;
                }
                if ("DELETE".equals(method)) {
                    String idText = path.substring("/api/users".length());
                    if (!idText.startsWith("/") || idText.length() <= 1 || idText.substring(1).contains("/")) {
                        sendJson(ex, 404, new JSONObject().put("error", "Не указан пользователь")); return;
                    }
                    long userId = Long.parseLong(idText.substring(1));
                    if (userId == session.userId) { sendJson(ex, 400, new JSONObject().put("error", "Нельзя удалить текущую учётную запись администратора")); return; }
                    if (!Db.deleteUser(userId, currentUserName())) { sendJson(ex, 404, new JSONObject().put("error", "Пользователь не найден или защищён от удаления")); return; }
                    sendJson(ex, 200, new JSONObject().put("status", "deleted")); return;
                }
                methodNotAllowed(ex); return;
            }

            if (path.equals("/api/backup.json") && "GET".equals(method)) {
                if ("guest".equals(session.role)) { sendJson(ex, 403, new JSONObject().put("error", "Гостю экспорт недоступен")); return; }
                JSONObject backup = BackupManager.exportAll();
                byte[] bytes = backup.toString().getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
                ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=kip-manager-backup.json");
                ex.getResponseHeaders().set("Cache-Control", "no-store");
                ex.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = ex.getResponseBody()) { out.write(bytes); }
                return;
            }
            if (path.equals("/api/backup/restore") && "POST".equals(method)) {
                if (!"admin".equals(session.role)) { sendJson(ex, 403, new JSONObject().put("error", "Восстановление доступно только администратору")); return; }
                try {
                    BackupManager.restore(readJson(ex));
                    sendJson(ex, 200, new JSONObject().put("status", "ok").put("message", "База данных восстановлена"));
                } catch (IllegalArgumentException e) { sendJson(ex, 400, new JSONObject().put("error", e.getMessage())); }
                catch (Exception e) { e.printStackTrace(); sendJson(ex, 500, new JSONObject().put("error", "Не удалось восстановить базу: " + e.getMessage())); }
                return;
            }

            if (path.startsWith("/api/devices/") && path.endsWith("/restore") && "POST".equals(method)) {
                String mid = path.substring("/api/devices/".length(), path.length() - "/restore".length());
                if (mid.isEmpty() || mid.contains("/")) {
                    sendJson(ex, 404, new JSONObject().put("error", "not found"));
                    return;
                }
                restoreDevice(ex, Long.parseLong(mid));
                return;
            }

            if (path.startsWith("/api/devices/") && path.endsWith("/photo") && "POST".equals(method)) {
                String mid = path.substring("/api/devices/".length(), path.length() - "/photo".length());
                if (mid.isEmpty() || mid.contains("/")) {
                    sendJson(ex, 404, new JSONObject().put("error", "not found"));
                    return;
                }
                uploadPhoto(ex, Long.parseLong(mid));
                return;
            }

            if (path.equals("/api/devices/deleted") && "GET".equals(method)) {
                listDeletedDevices(ex);
                return;
            }

            // API документов удалён вместе с таблицами документов.

            if (path.equals("/api/movements/document-excel")) {
                if (!"POST".equals(method)) { methodNotAllowed(ex); return; }
                JSONObject body = readJson(ex);
                long movementId = body.optLong("movementId", -1);
                JSONArray ids = body.optJSONArray("deviceIds");
                if (!Db.isExactWarehouseToKipMovement(movementId, ids)) {
                    sendJson(ex, 403, new JSONObject().put("error", "Документы доступны только для фактического перемещения «Склад → КИП». Обновите список перемещений и повторите попытку.")); return;
                }
                String documentType = body.optString("documentType", "").trim();
                if (!java.util.Set.of("import", "defect", "manometers").contains(documentType)) {
                    sendJson(ex, 400, new JSONObject().put("error", "Неизвестный тип документа")); return;
                }
                if (ids == null || ids.length() == 0) { sendJson(ex, 400, new JSONObject().put("error", "В перемещении нет приборов")); return; }
                if (!DOCUMENT_GENERATION.tryAcquire()) {
                    sendJson(ex, 429, new JSONObject().put("error", "Уже формируется другой документ. Повторите попытку немного позже."));
                    return;
                }
                Path tempFile = null;
                long startedAt = System.nanoTime();
                try {
                    tempFile = Files.createTempFile("kip-document-", ".xlsx");
                    logMemory("Excel: начало " + documentType);
                    MovementDocumentService.createToFile(documentType, ids, tempFile);
                    long fileSize = Files.size(tempFile);
                    String filename = switch (documentType) {
                        case "import" -> "На_ввоз_" + LocalDate.now() + ".xlsx";
                        case "defect" -> "Дефектные_ярлыки_" + LocalDate.now() + ".xlsx";
                        case "manometers" -> "Манометры_на_ввоз_" + LocalDate.now() + ".xlsx";
                        default -> "Документ_" + LocalDate.now() + ".xlsx";
                    };
                    ex.getResponseHeaders().set("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
                    ex.getResponseHeaders().set("Content-Disposition", "attachment; filename*=UTF-8''" + java.net.URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20"));
                    ex.getResponseHeaders().set("Cache-Control", "no-store");
                    ex.sendResponseHeaders(200, fileSize);
                    try (InputStream in = new BufferedInputStream(Files.newInputStream(tempFile)); OutputStream out = ex.getResponseBody()) {
                        in.transferTo(out);
                    }
                    System.out.printf(java.util.Locale.ROOT, "[Excel] %s: %.2f МБ, %.1f мс%n", documentType, fileSize / 1048576.0, (System.nanoTime() - startedAt) / 1_000_000.0);
                    logMemory("Excel: завершение " + documentType);
                } finally {
                    try { if (tempFile != null) Files.deleteIfExists(tempFile); }
                    finally { DOCUMENT_GENERATION.release(); }
                }
                return;
            }

            if (path.equals("/api/movements/batch")) {
                if (!"POST".equals(method)) { methodNotAllowed(ex); return; }
                JSONObject b = readJson(ex);
                JSONArray ids = b.optJSONArray("deviceIds");
                String eventDate = b.optString("eventDate", LocalDate.now().toString()).trim();
                String eventType = b.optString("eventType", "").trim();
                if (ids == null || ids.length() == 0 || eventType.isEmpty() || !eventDate.matches("\\d{4}-\\d{2}-\\d{2}")) {
                    sendJson(ex, 400, new JSONObject().put("error", "Укажите приборы, тип операции и корректную дату")); return;
                }
                Db.addDeviceMovementsBatch(ids, eventDate, eventType, emptyToNull(b.optString("fromPlace", "")),
                        emptyToNull(b.optString("toPlace", "")), emptyToNull(b.optString("note", "")), currentUserName());
                sendJson(ex, 201, new JSONObject().put("recorded", ids.length()));
                return;
            }

            if (path.equals("/api/movements/add-devices")) {
                if (!"POST".equals(method)) { methodNotAllowed(ex); return; }
                if ("guest".equalsIgnoreCase(session.role)) { sendJson(ex,403,new JSONObject().put("error","Гость может только просматривать данные")); return; }
                JSONObject body=readJson(ex); JSONArray ids=body.optJSONArray("deviceIds"); long movementId=body.optLong("movementId",0);
                try {
                    int added=Db.addDevicesToExistingMovement(movementId,ids,currentUserName());
                    sendJson(ex,200,new JSONObject().put("added",added));
                } catch(SQLException | IllegalArgumentException e) {
                    sendJson(ex,400,new JSONObject().put("error",e.getMessage()));
                }
                return;
            }

            if (path.equals("/api/movements/cancel")) {
                if (!"POST".equals(method)) { methodNotAllowed(ex); return; }
                JSONObject body = readJson(ex); JSONArray ids = body.optJSONArray("deviceIds");
                String batchId = body.optString("batchId", ""); long movementId = body.optLong("movementId", 0);
                if (ids == null || ids.length() == 0 || (batchId.isBlank() && movementId <= 0)) { sendJson(ex,400,new JSONObject().put("error","Укажите перемещение и приборы для отмены")); return; }
                int count = Db.cancelMovement(batchId, movementId, ids);
                sendJson(ex,200,new JSONObject().put("cancelled",count)); return;
            }

            if (path.equals("/api/movements") && "GET".equals(method)) {
                String search = "";
                int limit = 100, offset = 0;
                String query = ex.getRequestURI().getRawQuery();
                if (query != null) for (String part : query.split("&")) {
                    int eq = part.indexOf('=');
                    String key = eq >= 0 ? part.substring(0, eq) : part;
                    String value = eq >= 0 ? URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8) : "";
                    if ("q".equals(key)) search = value;
                    else if ("limit".equals(key)) { try { limit = Integer.parseInt(value); } catch (NumberFormatException ignored) {} }
                    else if ("offset".equals(key)) { try { offset = Integer.parseInt(value); } catch (NumberFormatException ignored) {} }
                }
                limit = Math.max(1, Math.min(limit, 500));
                offset = Math.max(0, offset);
                JSONArray rows = Db.getMovements(search, limit, offset);
                sendJsonGzip(ex, 200, rows);
                return;
            }

            if (path.matches("/api/devices/[0-9]+/movements")) {
                long deviceId = Long.parseLong(path.split("/")[3]);
                if ("GET".equals(method)) {
                    sendJson(ex, 200, new JSONObject().put("movements", Db.getDeviceMovementHistory(deviceId)));
                } else if ("POST".equals(method)) {
                    JSONObject b=readJson(ex);
                    String eventDate=b.optString("eventDate", LocalDate.now().toString()).trim();
                    String eventType=b.optString("eventType","").trim();
                    String mode=b.optString("mode","operation").trim();
                    if (!java.util.Set.of("operation","position","writeoff").contains(mode) || eventType.isEmpty() || !eventDate.matches("\\d{4}-\\d{2}-\\d{2}")) { sendJson(ex,400,new JSONObject().put("error","Укажите корректную дату и тип операции")); return; }
                    Long positionId = mode.equals("position") && b.has("positionId") ? b.optLong("positionId") : null;
                    if (mode.equals("position") && (positionId == null || positionId <= 0 || b.optString("toPlace","").isBlank())) { sendJson(ex,400,new JSONObject().put("error","Выберите новую позицию из справочника")); return; }
                    if (mode.equals("writeoff")) eventType = "Списан";
                    if (mode.equals("position")) eventType = "Смена позиции";
                    if (mode.equals("operation")) eventType = "Операция";
                    Db.addDeviceMovement(deviceId,eventDate,eventType,emptyToNull(b.optString("fromPlace","")),emptyToNull(b.optString("toPlace","")),emptyToNull(b.optString("note","")),currentUserName(),positionId,emptyToNull(b.optString("positionDescription","")),emptyToNull(b.optString("equipment","")));
                    sendJson(ex,201,new JSONObject().put("movements",Db.getDeviceMovementHistory(deviceId)));
                } else methodNotAllowed(ex);
                return;
            }

            if (path.equals("/api/devices")) {
                if ("GET".equals(method)) listDevices(ex);
                else if ("POST".equals(method)) createDevice(ex);
                else methodNotAllowed(ex);
                return;
            }

            if (path.startsWith("/api/devices/")) {
                String tail = path.substring("/api/devices/".length());
                if (tail.isEmpty() || tail.contains("/")) {
                    sendJson(ex, 404, new JSONObject().put("error", "not found"));
                    return;
                }
                long id = Long.parseLong(tail);
                switch (method) {
                    case "GET"    -> getDevice(ex, id);
                    case "PUT"    -> updateDevice(ex, id);
                    case "DELETE" -> deleteDevice(ex, id);
                    default       -> methodNotAllowed(ex);
                }
                return;
            }

            if (path.equals("/api/audit")) { audit(ex); return; }
            if (path.equals("/api/stats")) { stats(ex); return; }

            sendJson(ex, 404, new JSONObject().put("error", "unknown endpoint"));
        } catch (NumberFormatException e) {
            sendJson(ex, 400, new JSONObject().put("error", "invalid id"));
        } catch (SQLException e) {
            e.printStackTrace();
            sendJson(ex, 500, new JSONObject().put("error", "db error: " + e.getMessage()));
        } catch (Exception e) {
            e.printStackTrace();
            sendJson(ex, 500, new JSONObject().put("error", e.getMessage()));
        } finally {
            CURRENT_SESSION.remove();
            ex.close();
        }
    }

    private void listDeletedDevices(HttpExchange ex) throws IOException, SQLException {
        List<Device> devices = Db.getDeletedDevices();
        JSONArray arr = new JSONArray();
        for (Device d : devices) arr.put(toJson(d));
        // Корзина — тоже потенциально большой массив, сжимаем.
        sendJsonGzip(ex, 200, arr);
    }

    private void restoreDevice(HttpExchange ex, long id) throws IOException, SQLException {
        boolean ok = Db.restoreDevice(id, currentUserName());
        if (!ok) {
            sendJson(ex, 404, new JSONObject().put("error", "not found"));
        } else {
            sendJson(ex, 200, new JSONObject().put("status", "restored"));
        }
    }

    private void uploadPhoto(HttpExchange ex, long id) throws IOException, SQLException {
        Device d = Db.getDevice(id);
        if (d == null) {
            sendJson(ex, 404, new JSONObject().put("error", "device not found"));
            return;
        }

        byte[] raw;
        try (InputStream in = ex.getRequestBody()) {
            raw = readLimited(in, MAX_PHOTO_BYTES);
        }

        if (raw != null) {
            System.out.printf("[HTTP IN ] %s %s | Получено от клиента: %d байт (фото)%n", ex.getRequestMethod(), ex.getRequestURI().getPath(), raw.length);
        }

        if (raw == null) { sendJson(ex, 413, new JSONObject().put("error", "file too large")); return; }
        if (raw.length == 0) { sendJson(ex, 400, new JSONObject().put("error", "empty body")); return; }

        BufferedImage src;
        try { src = ImageIO.read(new ByteArrayInputStream(raw)); } catch (IOException e) { src = null; }
        if (src == null) { sendJson(ex, 415, new JSONObject().put("error", "unsupported image format")); return; }

        Files.createDirectories(PHOTOS_DIR);

        String base = "photo_" + id + "_" + System.currentTimeMillis();
        byte[] fullBytes = compressJpeg(src, PHOTO_MAX_SIDE, TARGET_PHOTO_BYTES);
        String fullName = base + ".jpg";
        Path fullPath = PHOTOS_DIR.resolve(fullName);
        Files.write(fullPath, fullBytes);

        byte[] thumbBytes = compressJpeg(src, THUMB_MAX_SIDE, Long.MAX_VALUE);
        String thumbName = base + "_thumb.jpg";
        Path thumbPath = PHOTOS_DIR.resolve(thumbName);
        Files.write(thumbPath, thumbBytes);

        deletePhotoFilesIfAny(d);

        String photoPath = "photos/" + fullName;
        String thumbRel  = "photos/" + thumbName;
        Db.updatePhotoPaths(id, photoPath, thumbRel, currentUserName());

        JSONObject resp = toJson(Db.getDevice(id));
        resp.put("changes", "фото " + fullBytes.length / 1024 + " КБ, миниатюра " + thumbBytes.length / 1024 + " КБ");
        sendJson(ex, 200, resp);
    }

    private static byte[] readLimited(InputStream in, long limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > limit) return null;
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static byte[] compressJpeg(BufferedImage src, int maxSide, long target) throws IOException {
        int w = src.getWidth(), h = src.getHeight();
        if (w > maxSide || h > maxSide) {
            if (w >= h) { h = Math.round(h * (float) maxSide / w); w = maxSide; }
            else        { w = Math.round(w * (float) maxSide / h); h = maxSide; }
        }
        BufferedImage rgb = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, w, h);
            g.drawImage(src, 0, 0, w, h, null);
        } finally {
            g.dispose();
        }

        float[] qualities = {0.85f, 0.75f, 0.65f, 0.55f, 0.45f, 0.35f};
        byte[] best = null;
        for (float q : qualities) {
            byte[] bytes = writeJpeg(rgb, q);
            best = bytes;
            if (bytes.length <= target) break;
        }
        return best;
    }

    private static byte[] writeJpeg(BufferedImage img, float quality) throws IOException {
        Iterator<ImageWriter> it = ImageIO.getImageWritersByFormatName("jpeg");
        if (!it.hasNext()) throw new IOException("no JPEG writer");
        ImageWriter writer = it.next();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(bos)) {
            writer.setOutput(ios);
            ImageWriteParam p = writer.getDefaultWriteParam();
            p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            p.setCompressionQuality(quality);
            writer.write(null, new IIOImage(img, null, null), p);
        } finally {
            writer.dispose();
        }
        return bos.toByteArray();
    }

    private static void deletePhotoFilesIfAny(Device d) {
        deleteIfInsidePhotos(d.photoPath);
        deleteIfInsidePhotos(d.photoThumbPath);
    }

    private static void deleteIfInsidePhotos(String rel) {
        if (rel == null || !rel.startsWith("photos/")) return;
        String name = rel.substring("photos/".length());
        if (name.isEmpty() || name.contains("/") || name.contains("\\") || name.contains("..")) return;
        try { Files.deleteIfExists(PHOTOS_DIR.resolve(name)); } catch (IOException ignored) { }
    }

    private void listDevices(HttpExchange ex) throws IOException, SQLException {
        // ETag вычисляется по ревизии SQLite, а не по времени запроса.
        // Триггеры БД меняют её при создании, редактировании, удалении и восстановлении прибора.
        String etag = "\"devices-" + Db.getDevicesRevision() + "\"";
        ex.getResponseHeaders().set("ETag", etag);
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        String clientTag = ex.getRequestHeaders().getFirst("If-None-Match");
        if (etag.equals(clientTag)) {
            ex.sendResponseHeaders(304, -1);
            ex.close();
            return;
        }

        List<Device> devices = Db.getAllDevices();
        JSONArray arr = new JSONArray();
        for (Device d : devices) arr.put(toJson(d));
        // Основной массив — самый большой ответ, сжимаем. ETag сохраняется и при gzip.
        sendJsonGzip(ex, 200, arr);
    }

    private void getDevice(HttpExchange ex, long id) throws IOException, SQLException {
        Device d = Db.getDevice(id);
        if (d == null) sendJson(ex, 404, new JSONObject().put("error", "not found"));
        else sendJson(ex, 200, toJson(d));
    }

    private void createDevice(HttpExchange ex) throws IOException, SQLException {
        JSONObject body = readJson(ex);
        Device d = fromJson(body, 0);
        long id = Db.createDevice(d, currentUserName());
        d.id = id;
        sendJson(ex, 201, toJson(Db.getDevice(id)));
    }

    private void updateDevice(HttpExchange ex, long id) throws IOException, SQLException {
        JSONObject body = readJson(ex);

        Device oldDevice = Db.getDevice(id);
        if (oldDevice == null) {
            sendJson(ex, 404, new JSONObject().put("error", "not found"));
            return;
        }

        Device d = fromJson(body, id);
        boolean forceClearPhoto = body.has("photoPath") && body.isNull("photoPath");

        try {
            boolean ok = Db.updateDevice(d, currentUserName(), forceClearPhoto);
            if (!ok) {
                sendJson(ex, 404, new JSONObject().put("error", "not found"));
            } else {
                if (forceClearPhoto) {
                    deletePhotoFilesIfAny(oldDevice);
                }
                sendJson(ex, 200, toJson(Db.getDevice(id)));
            }
        } catch (OptimisticLockException e) {
            sendJson(ex, 409, new JSONObject()
                    .put("error", "conflict")
                    .put("message", "Прибор уже был изменён другим пользователем. Обновите данные и попробуйте снова.")
                    .put("expectedVersion", e.expectedVersion)
                    .put("actualVersion", e.actualVersion));
        }
    }

    private void deleteDevice(HttpExchange ex, long id) throws IOException, SQLException {
        boolean ok = Db.deleteDevice(id, currentUserName());
        if (!ok) {
            sendJson(ex, 404, new JSONObject().put("error", "not found"));
        } else {
            ex.sendResponseHeaders(204, -1);
        }
    }

    private void audit(HttpExchange ex) throws IOException, SQLException {
        int limit = 50, offset = 0;
        String q = ex.getRequestURI().getRawQuery();
        if (q != null) {
            for (String part : q.split("&")) {
                int eq = part.indexOf('=');
                String key = eq >= 0 ? part.substring(0, eq) : part;
                String value = eq >= 0 ? URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8) : "";
                if ("limit".equals(key)) { try { limit = Integer.parseInt(value); } catch (NumberFormatException ignored) {} }
                else if ("offset".equals(key)) { try { offset = Integer.parseInt(value); } catch (NumberFormatException ignored) {} }
            }
        }
        limit = Math.max(1, Math.min(limit, 500));
        offset = Math.max(0, offset);
        List<String[]> rows = Db.getAudit(limit, offset);
        JSONArray arr = new JSONArray();
        for (String[] r : rows) {
            arr.put(new JSONObject()
                    .put("when", r[0] == null ? "" : r[0])
                    .put("who", r[1] == null ? "" : r[1])
                    .put("action", r[2] == null ? "" : r[2])
                    .put("details", r[3] == null ? "" : r[3])
                    .put("name", r[4] == null ? "—" : r[4])
                    .put("serialNumber", r[5] == null ? "—" : r[5])
                    .put("deviceId", r.length > 6 && r[6] != null ? Long.parseLong(r[6]) : JSONObject.NULL));
        }
        // Вместо sendJson используем sendJsonGzip, так как журнал может быть большим
        sendJsonGzip(ex, 200, arr);
    }

    private static void logMemory(String stage) {
        Runtime r = Runtime.getRuntime();
        long used = r.totalMemory() - r.freeMemory();
        System.out.printf(java.util.Locale.ROOT, "[RAM] %s | heap used %.1f МБ / committed %.1f МБ / max %.1f МБ%n",
                stage, used / 1048576.0, r.totalMemory() / 1048576.0, r.maxMemory() / 1048576.0);
    }

    private void stats(HttpExchange ex) throws IOException, SQLException {
        sendJson(ex, 200, Db.getDeviceStats());
    }

    @SuppressWarnings("deprecation")
    private static byte[] createImportWorkbook(JSONArray ids) throws IOException, SQLException {
        record ImportGroup(String sensorType, String operation, String basis) implements Comparable<ImportGroup> {
            public int compareTo(ImportGroup other) {
                int c = sensorType.compareToIgnoreCase(other.sensorType);
                if (c == 0) c = operation.compareToIgnoreCase(other.operation);
                if (c == 0) c = basis.compareToIgnoreCase(other.basis);
                return c;
            }
        }
        Map<ImportGroup, List<String>> groups = new TreeMap<>();
        for (int i = 0; i < ids.length(); i++) {
            long id = ids.optLong(i, -1);
            if (id <= 0) continue;
            Device device = Db.getDevice(id);
            if (device == null) continue;
            JSONObject details;
            try { details = new JSONObject(device.detailsJson == null ? "{}" : device.detailsJson); }
            catch (Exception ignored) { details = new JSONObject(); }
            String sensor = details.optString("sensorType", device.name == null ? "Тип не указан" : device.name).trim();
            if (sensor.isBlank()) sensor = "Тип не указан";
            String category = details.optString("category", "").trim().toUpperCase();
            String operation = "П".equals(category) ? "Поверка" : "К".equals(category) ? "Калибровка" : "Не указано";
            String basis = firstNonBlank(details, "importBasis", "basis", "importReason", "reason");
            if (basis.isBlank()) basis = "Не указано";
            ImportGroup key = new ImportGroup(sensor, operation, basis);
            groups.computeIfAbsent(key, k -> new java.util.ArrayList<>()).add(
                    device.serialNumber == null || device.serialNumber.isBlank() ? "Без номера" : device.serialNumber.trim());
        }
        if (groups.isEmpty()) throw new IOException("Не удалось получить приборы выбранного перемещения");
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("На ввоз");
            sheet.setDisplayGridlines(false);
            sheet.setColumnWidth(0, 7 * 256); sheet.setColumnWidth(1, 42 * 256);
            sheet.setColumnWidth(2, 18 * 256); sheet.setColumnWidth(3, 58 * 256);
            sheet.setColumnWidth(4, 13 * 256); sheet.setColumnWidth(5, 24 * 256);
            Font titleFont = wb.createFont(); titleFont.setBold(true); titleFont.setFontHeightInPoints((short)14);
            Font headerFont = wb.createFont(); headerFont.setBold(true); headerFont.setColor(IndexedColors.WHITE.getIndex());
            CellStyle titleStyle = wb.createCellStyle(); titleStyle.setFont(titleFont); titleStyle.setAlignment(HorizontalAlignment.CENTER); titleStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            CellStyle headerStyle = wb.createCellStyle(); headerStyle.setFont(headerFont); headerStyle.setFillForegroundColor(IndexedColors.DARK_BLUE.getIndex()); headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND); headerStyle.setAlignment(HorizontalAlignment.CENTER); headerStyle.setVerticalAlignment(VerticalAlignment.CENTER); headerStyle.setWrapText(true);
            CellStyle cellStyle = wb.createCellStyle(); cellStyle.setVerticalAlignment(VerticalAlignment.CENTER); cellStyle.setWrapText(true); cellStyle.setBorderBottom(BorderStyle.THIN); cellStyle.setBorderTop(BorderStyle.THIN); cellStyle.setBorderLeft(BorderStyle.THIN); cellStyle.setBorderRight(BorderStyle.THIN);
            Row title = sheet.createRow(0); title.setHeightInPoints(30); Cell tc = title.createCell(0); tc.setCellValue("Приборы с ТЭС на ввоз в цех КИП " + LocalDate.now().format(DateTimeFormatter.ofPattern("dd.MM.yyyy")) + " г."); tc.setCellStyle(titleStyle); sheet.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(0,0,0,5));
            Row header = sheet.createRow(2); header.setHeightInPoints(30);
            String[] columns = {"№", "Тип СИ", "Вид работ", "Заводские номера", "Количество", "Основание ввоза"};
            for (int c=0;c<columns.length;c++){ Cell cell=header.createCell(c); cell.setCellValue(columns[c]); cell.setCellStyle(headerStyle); }
            int rowNum=3, index=1;
            for (Map.Entry<ImportGroup,List<String>> entry : groups.entrySet()) {
                Row row=sheet.createRow(rowNum++); row.setHeightInPoints(Math.max(24, Math.min(90, 18 + entry.getValue().size()*2)));
                String serials=String.join("; ", entry.getValue()) + ";";
                Object[] values={index++,entry.getKey().sensorType(),entry.getKey().operation(),serials,entry.getValue().size(),entry.getKey().basis()};
                for(int c=0;c<values.length;c++){Cell cell=row.createCell(c); if(values[c] instanceof Number n) cell.setCellValue(n.doubleValue()); else cell.setCellValue(String.valueOf(values[c])); cell.setCellStyle(cellStyle);}
            }
            sheet.createFreezePane(0,3); sheet.setAutoFilter(new org.apache.poi.ss.util.CellRangeAddress(2, rowNum-1, 0, 5));
            sheet.getPrintSetup().setLandscape(true); sheet.getPrintSetup().setPaperSize(PrintSetup.A4_PAPERSIZE);
            sheet.setFitToPage(true); sheet.getPrintSetup().setFitWidth((short)1); sheet.getPrintSetup().setFitHeight((short)0);
            sheet.setMargin(Sheet.LeftMargin,0.35); sheet.setMargin(Sheet.RightMargin,0.35); sheet.setMargin(Sheet.TopMargin,0.5); sheet.setMargin(Sheet.BottomMargin,0.5);
            wb.write(bytes); return bytes.toByteArray();
        }
    }

    @SuppressWarnings("deprecation")
    private static byte[] createDefectLabelsWorkbook(JSONArray ids) throws IOException, SQLException {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            Font titleFont = wb.createFont(); titleFont.setBold(true); titleFont.setFontHeightInPoints((short)14);
            Font labelFont = wb.createFont(); labelFont.setBold(true);
            CellStyle titleStyle = wb.createCellStyle(); titleStyle.setFont(titleFont); titleStyle.setAlignment(HorizontalAlignment.CENTER);
            CellStyle keyStyle = wb.createCellStyle(); keyStyle.setFont(labelFont); keyStyle.setVerticalAlignment(VerticalAlignment.CENTER); keyStyle.setWrapText(true);
            CellStyle valueStyle = wb.createCellStyle(); valueStyle.setVerticalAlignment(VerticalAlignment.CENTER); valueStyle.setWrapText(true);
            CellStyle borderStyle = wb.createCellStyle(); borderStyle.cloneStyleFrom(valueStyle); borderStyle.setBorderBottom(BorderStyle.THIN); borderStyle.setBorderTop(BorderStyle.THIN); borderStyle.setBorderLeft(BorderStyle.THIN); borderStyle.setBorderRight(BorderStyle.THIN);
            int made = 0;
            for (int i=0;i<ids.length();i++) {
                long id=ids.optLong(i,-1); if(id<=0) continue; Device d=Db.getDevice(id); if(d==null) continue;
                JSONObject x; try{x=new JSONObject(d.detailsJson==null?"{}":d.detailsJson);}catch(Exception e){x=new JSONObject();}
                Sheet sh=wb.createSheet("Ярлык " + (++made)); sh.setDisplayGridlines(false);
                sh.setColumnWidth(0, 34*256); sh.setColumnWidth(1, 65*256);
                Row r=sh.createRow(0); r.setHeightInPoints(25); Cell c=r.createCell(0); c.setCellValue("АО «Омский каучук»"); c.setCellStyle(titleStyle); sh.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(0,0,0,1));
                r=sh.createRow(1); r.setHeightInPoints(22); c=r.createCell(0); c.setCellValue("Подразделение/код"); c.setCellStyle(keyStyle); c=r.createCell(1); c.setCellValue("ТЭС/32"); c.setCellStyle(valueStyle);
                r=sh.createRow(2); r.setHeightInPoints(32); c=r.createCell(0); c.setCellValue("ДЕФЕКТНЫЙ ЯРЛЫК №"); c.setCellStyle(titleStyle); sh.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(2,2,0,1));
                String sensor=firstNonBlank(x,"sensorType"); if(sensor.isBlank()) sensor=d.name==null?"":d.name;
                String category=x.optString("category",""); String operation="П".equalsIgnoreCase(category)?"Поверка":"К".equalsIgnoreCase(category)?"Калибровка":"";
                String[][] fields={{"1. Наименование и тип СИиА",sensor},{"2. Заводской №",d.serialNumber==null?"":d.serialNumber},{"3. Инв.№",firstNonBlank(x,"inventoryNumber","inventoryNo","inventory")},{"4. Диапазон измерений",firstNonBlank(x,"measurementRange","scaleRange")}, {"5. Дополнительные требования",operation},{"6. СИ в поверку сдал","А.В.Ерыгин    " + LocalDate.now().format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))},{"7. СИ в ТОЗ получил",""},{"8. Выявленные дефекты",""},{"9. Перечень использованных комплектующих и материалов",""},{"ТОЗ выполнил",""},{"Руководитель подразделения по ремонту СИиА",""},{"Калибровку выполнил",""},{"Оттиск клейма",""}};
                int row=3; for(String[] f:fields){ r=sh.createRow(row++); r.setHeightInPoints((f[0].startsWith("8.")||f[0].startsWith("9.")||f[0].startsWith("Руководитель"))?42:27); c=r.createCell(0); c.setCellValue(f[0]); c.setCellStyle(keyStyle); c=r.createCell(1); c.setCellValue(f[1]); c.setCellStyle(borderStyle); }
                sh.getPrintSetup().setPaperSize(PrintSetup.A4_PAPERSIZE); sh.getPrintSetup().setLandscape(false); sh.setFitToPage(true); sh.getPrintSetup().setFitWidth((short)1); sh.getPrintSetup().setFitHeight((short)1); sh.setMargin(Sheet.LeftMargin,0.35); sh.setMargin(Sheet.RightMargin,0.35); sh.setMargin(Sheet.TopMargin,0.4); sh.setMargin(Sheet.BottomMargin,0.4);
                wb.setPrintArea(wb.getSheetIndex(sh),0,1,0,row-1);
            }
            if(made==0) throw new IOException("Не удалось получить выбранные приборы");
            wb.write(bytes); return bytes.toByteArray();
        }
    }

    private static byte[] createThirdDocumentTemplate() throws IOException {
        try (XSSFWorkbook wb=new XSSFWorkbook(); ByteArrayOutputStream bytes=new ByteArrayOutputStream()) {
            Sheet sh=wb.createSheet("Документ 3"); sh.setDisplayGridlines(false); sh.setColumnWidth(0,10*256); sh.setColumnWidth(1,34*256); sh.setColumnWidth(2,48*256); sh.setColumnWidth(3,24*256);
            Font f=wb.createFont(); f.setBold(true); f.setFontHeightInPoints((short)15); CellStyle title=wb.createCellStyle(); title.setFont(f); title.setAlignment(HorizontalAlignment.CENTER);
            Row r=sh.createRow(0); r.setHeightInPoints(32); Cell c=r.createCell(0); c.setCellValue("ДОКУМЕНТ № 3 — ШАБЛОН"); c.setCellStyle(title); sh.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(0,0,0,3));
            String[] h={"№","Наименование поля","Значение","Примечание"}; r=sh.createRow(2); for(int i=0;i<h.length;i++){c=r.createCell(i);c.setCellValue(h[i]);}
            for(int i=1;i<=15;i++){r=sh.createRow(i+2);r.createCell(0).setCellValue(i);r.createCell(1).setCellValue("Поле " + i);r.createCell(2).setCellValue("");r.createCell(3).setCellValue("");}
            sh.createFreezePane(0,3); sh.setAutoFilter(new org.apache.poi.ss.util.CellRangeAddress(2,17,0,3)); wb.write(bytes); return bytes.toByteArray();
        }
    }

    private static String firstNonBlank(JSONObject obj, String... keys) {
        for (String key : keys) { String value = obj.optString(key, "").trim(); if (!value.isBlank()) return value; }
        return "";
    }

    private static JSONObject toJson(Device d) {
        JSONObject result;
        try { result = new JSONObject(d.detailsJson == null || d.detailsJson.isBlank() ? "{}" : d.detailsJson); }
        catch (Exception ignored) { result = new JSONObject(); }
        result.put("id", d.id).put("serialNumber", d.serialNumber == null ? "" : d.serialNumber)
                .put("name", d.name == null ? "" : d.name).put("location", d.location == null ? "" : d.location)
                .put("lastVerification", d.lastVerification == null ? "" : d.lastVerification)
                .put("nextVerification", d.nextVerification == null ? "" : d.nextVerification)
                .put("photoPath", (d.photoPath == null || d.photoPath.trim().isEmpty()) ? JSONObject.NULL : d.photoPath)
                .put("photoThumbPath", (d.photoThumbPath == null || d.photoThumbPath.trim().isEmpty()) ? JSONObject.NULL : d.photoThumbPath)
                .put("version", d.version).put("createdAt", d.createdAt == null ? "" : d.createdAt);
        return result;
    }

    private static Device fromJson(JSONObject o, long id) {
        Device d = new Device(); d.id = id;
        d.serialNumber = emptyToNull(o.optString("serialNumber", null)); d.name = o.optString("name", null);
        d.location = o.optString("location", null); d.lastVerification = emptyToNull(o.optString("lastVerification", null));
        d.nextVerification = emptyToNull(o.optString("nextVerification", null)); d.photoPath = emptyToNull(o.optString("photoPath", null));
        d.photoThumbPath = emptyToNull(o.optString("photoThumbPath", null)); d.version = o.optInt("version", 0);
        JSONObject details = new JSONObject();
        String[] keys = {"sensorType","unit","scaleMin","scaleMax","category","mpi","accuracyClass","redLine","writeOff","deferredVerification","movement","rowNumber","groupName","positionName","workflowStatus","workflowMovedAt","referencePositionId","importBasis","basis","importReason","reason"};
        for (String key : keys) if (o.has(key)) details.put(key, o.opt(key));
        // Поле даты списания не должно случайно переводить обычный прибор в статус «Списан».
        String workflowStatus = details.optString("workflowStatus", "WAREHOUSE");
        if (!"WRITTEN_OFF".equals(workflowStatus)) details.put("writeOff", "");
        d.detailsJson = details.toString(); return d;
    }

    private static String emptyToNull(String s) { return s == null || s.trim().isEmpty() ? null : s; }

    private static JSONObject readJson(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] bytes = in.readAllBytes();
            String body = new String(bytes, StandardCharsets.UTF_8);

            // Логируем размер принятого JSON, если он не пустой (GET-запросы обычно пустые)
            if (bytes.length > 0) {
                System.out.printf("[HTTP IN ] %s %s | Получено от клиента: %d байт (JSON)%n", ex.getRequestMethod(), ex.getRequestURI().getPath(), bytes.length);
            }

            return body.isEmpty() ? new JSONObject() : new JSONObject(body);
        }
    }

    /** Обычный JSON-ответ без сжатия. */
    private static void sendJson(HttpExchange ex, int code, Object body) throws IOException {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = ex.getResponseBody()) { out.write(bytes); }

        System.out.printf("[HTTP OUT] %s %s | Отправлено: %d байт (без сжатия)%n", ex.getRequestMethod(), ex.getRequestURI().getPath(), bytes.length);
    }

    /**
     * JSON-ответ с gzip, если клиент прислал Accept-Encoding: gzip.
     * Используется для больших массивов (/api/devices, /api/devices/deleted, /api/audit).
     */
    private static void sendJsonGzip(HttpExchange ex, int code, Object body) throws IOException {
        byte[] raw = body.toString().getBytes(StandardCharsets.UTF_8);
        boolean gzip = acceptsGzip(ex) && raw.length >= 1024;
        byte[] out = raw;
        if (gzip) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(64, raw.length / 3));
            try (GZIPOutputStream gz = new GZIPOutputStream(bos)) { gz.write(raw); }
            out = bos.toByteArray();
            ex.getResponseHeaders().set("Content-Encoding", "gzip");
        }
        ex.getResponseHeaders().set("Vary", "Accept-Encoding");
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        ex.sendResponseHeaders(code, out.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(out); }

        if (gzip) {
            long saved = raw.length - out.length;
            double ratio = 100.0 - ((double) out.length / raw.length * 100.0);
            System.out.printf("[HTTP OUT] %s %s | Исходный: %d байт | Отправлено (gzip): %d байт | Экономия: %d байт (%.1f%%)%n",
                    ex.getRequestMethod(), ex.getRequestURI().getPath(), raw.length, out.length, saved, ratio);
        } else {
            System.out.printf("[HTTP OUT] %s %s | Отправлено: %d байт (без сжатия)%n", ex.getRequestMethod(), ex.getRequestURI().getPath(), out.length);
        }
    }

    private static boolean acceptsGzip(HttpExchange ex) {
        String header = ex.getRequestHeaders().getFirst("Accept-Encoding");
        if (header == null) return false;
        for (String part : header.split(",")) {
            String enc = part.trim().toLowerCase();
            int semi = enc.indexOf(';');
            String name = semi >= 0 ? enc.substring(0, semi).trim() : enc;
            if (name.equals("gzip") || name.equals("x-gzip")) {
                if (semi >= 0) {
                    String q = enc.substring(semi + 1).trim();
                    if (q.startsWith("q=")) {
                        try { if (Double.parseDouble(q.substring(2)) == 0d) return false; }
                        catch (NumberFormatException ignored) { }
                    }
                }
                return true;
            }
        }
        return false;
    }

    private static void methodNotAllowed(HttpExchange ex) throws IOException {
        sendJson(ex, 405, new JSONObject().put("error", "method not allowed"));
    }


}
