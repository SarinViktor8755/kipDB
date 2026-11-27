package org.example;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.concurrent.Executors;

public class Main {

    public static final int PORT = 8080;

    public static void main(String[] args) throws Exception {
        long appStart = System.nanoTime();
        boolean newDatabase = !Files.exists(Db.getDatabasePath());
        initStep("SQLite / миграции", () -> Db.init());
        initStep("Рабочие процессы", () -> WorkflowDb.init());
        initStep("Справочник позиций", () -> PositionDirectory.init(newDatabase));
        initStep("График приборов", () -> ChartDb.init());
        System.out.println("[START] SQLite: " + Db.getDatabasePath());
        System.out.println("[START] База: " + (newDatabase ? "создана впервые" : "существующая"));
        if (newDatabase) {
            System.out.println("[START] Для новой базы загружен справочник исходных позиций.");
            System.out.println("[START] Создан администратор: логин Admin, пароль vfckjgegst");
        }
        long countStart = System.nanoTime();
        long deviceCount = Db.countActiveDevices();
        System.out.printf("[START] Активных приборов: %d (%.1f мс)%n", deviceCount, (System.nanoTime() - countStart) / 1_000_000.0);
        System.out.println("[START] Пользователей: " + Db.getUsersPublic().length() + " (включая администратора)");

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/api", new ApiHandler());
        server.createContext("/photos", new PhotoHandler());
        server.createContext("/", new StaticHandler());
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
        System.out.printf("[START] HTTP-сервер запущен за %.1f мс; всего запуск %.1f мс%n",
                (System.nanoTime() - appStart) / 1_000_000.0, (System.nanoTime() - appStart) / 1_000_000.0);
        System.out.println("Сервер: http://localhost:" + PORT + "/");
        System.out.println("Для остановки нажмите Ctrl+C");
    }

    private static void initStep(String name, SqlAction action) throws Exception {
        long started = System.nanoTime();
        System.out.println("[START] " + name + " — начало");
        action.run();
        System.out.printf("[START] %s — готово за %.1f мс%n", name, (System.nanoTime() - started) / 1_000_000.0);
    }

    @FunctionalInterface
    private interface SqlAction { void run() throws Exception; }
}
