package org.example;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Генерация документов из отдельных пользовательских Excel-шаблонов. */
public final class MovementDocumentService {
    private static final String IMPORT_TEMPLATE = "/templates/import-template.xlsx";
    private static final String DEFECT_TEMPLATE = "/templates/defect-template.xlsx";
    private static final String MANOMETERS_TEMPLATE = "/templates/manometers-template.xlsx";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy");

    private MovementDocumentService() {}

    public static void createToFile(String type, JSONArray ids, java.nio.file.Path target)
            throws IOException, java.sql.SQLException {
        long allStarted = System.nanoTime();
        long stage = System.nanoTime();
        List<DeviceData> devices = loadDevices(ids);
        logStage(type, "загрузка приборов из БД", stage, "приборов=" + devices.size());
        if (devices.isEmpty()) throw new IOException("В перемещении нет доступных приборов");

        String resource = switch (type) {
            case "import" -> IMPORT_TEMPLATE;
            case "defect" -> DEFECT_TEMPLATE;
            case "manometers" -> MANOMETERS_TEMPLATE;
            default -> throw new IOException("Неизвестный тип документа");
        };
        stage = System.nanoTime();
        try (InputStream in = MovementDocumentService.class.getResourceAsStream(resource)) {
            if (in == null) throw new IOException("Не найден Excel-шаблон: " + resource);
            logStage(type, "открытие потока шаблона", stage, "файл=" + resource);
            stage = System.nanoTime();
            try (XSSFWorkbook wb = new XSSFWorkbook(in)) {
                logStage(type, "загрузка шаблона в Workbook", stage,
                        "листов=" + wb.getNumberOfSheets() + ", стилей=" + wb.getNumCellStyles());
                int stylesBefore = wb.getNumCellStyles();
                stage = System.nanoTime();
                switch (type) {
                    case "import" -> fillImport(wb, devices);
                    case "defect" -> fillDefects(wb, devices);
                    case "manometers" -> fillManometers(wb, devices);
                }
                // После заполнения все нужные значения уже перенесены в Workbook.
                // Освобождаем список и разобранные details_json до сериализации XLSX.
                devices.clear();
                logStage(type, "заполнение листов", stage,
                        "листов=" + wb.getNumberOfSheets() + ", строк=" + countRows(wb)
                                + ", стилей до/после=" + stylesBefore + "/" + wb.getNumCellStyles());
                stage = System.nanoTime();
                try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(target))) {
                    wb.write(out);
                    out.flush();
                }
                logStage(type, "запись файла", stage, "байт=" + Files.size(target));
                stage = System.nanoTime();
            }
            logStage(type, "закрытие Workbook", stage, "ресурсы закрыты через try-with-resources");
        }
        logStage(type, "полная генерация", allStarted, "");
    }

    private static List<DeviceData> loadDevices(JSONArray ids) throws java.sql.SQLException {
        List<Long> requested = new ArrayList<>();
        if (ids != null) for (int i = 0; i < ids.length(); i++) {
            long id = ids.optLong(i, -1);
            if (id > 0) requested.add(id);
        }
        List<DeviceData> result = new ArrayList<>();
        for (Device d : Db.getDevicesByIds(requested)) {
            JSONObject x;
            try { x = new JSONObject(d.detailsJson == null ? "{}" : d.detailsJson); }
            catch (Exception e) { x = new JSONObject(); }
            result.add(new DeviceData(d, x));
        }
        return result;
    }

    private record DeviceData(Device device, JSONObject fields) {
        String serial() { return clean(device.serialNumber); }
        String sensor() {
            String value = first(fields, "sensorType");
            return value.isBlank() ? clean(device.name) : value;
        }
        String operation() {
            String category = first(fields, "category").trim().toUpperCase(Locale.ROOT);
            if (category.equals("П") || category.contains("ПОВЕР")) return "Поверка";
            if (category.equals("К") || category.contains("КАЛИБ")) return "Калибровка";
            return "Не указано";
        }
        String unit() { return first(fields, "unit"); }
        String range() {
            String min = first(fields, "scaleMin");
            String max = first(fields, "scaleMax");
            if (min.isBlank() && max.isBlank()) return first(fields, "measurementRange", "scaleRange");
            String value = (min.isBlank() ? "" : min) + " ÷ " + (max.isBlank() ? "" : max);
            return appendUnit(value.trim(), unit());
        }
        String redLine() { return appendUnit(first(fields, "redLine"), unit()); }
        boolean isManometer() { return !first(fields, "redLine").isBlank(); }
    }

    /** Документ «На ввоз»: одна группа на тип + П/К + основание (график/заказ). */
    private static void fillImport(XSSFWorkbook wb, List<DeviceData> devices) throws IOException, java.sql.SQLException {
        Sheet sh = wb.getSheet("На ввоз");
        if (sh == null) throw new IOException("В шаблоне отсутствует лист «На ввоз»");
        Set<Long> chartIds = ChartDb.getDeviceIds();
        record Key(String sensor, String operation, String basis) {}
        Map<Key, List<String>> groups = new TreeMap<>(Comparator
                .comparing(Key::sensor, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Key::operation)
                .thenComparing(Key::basis));
        for (DeviceData d : devices) {
            String sensor = d.sensor().isBlank() ? "Тип не указан" : d.sensor();
            String basis = chartIds.contains(d.device.id) ? "По графику" : "По заказу";
            groups.computeIfAbsent(new Key(sensor, d.operation(), basis), k -> new ArrayList<>())
                    .add(d.serial().isBlank() ? "Без номера" : d.serial());
        }
        Cell title = getCell(sh, 0, 1);
        title.setCellValue("Приборы с ТЭС на ввоз в цех КИП " + LocalDate.now().format(DATE) + " г.");

        // В шаблоне блок занимает 5 строк: тип, номера, количество и две пустые строки.
        int groupIndex = 0;
        for (Map.Entry<Key, List<String>> entry : groups.entrySet()) {
            int base = 2 + groupIndex * 5;
            copyImportBlockStyleIfNeeded(sh, base);
            getCell(sh, base, 1).setCellValue("Тип СИ: " + entry.getKey().sensor() + " (" + entry.getKey().operation() + ")");
            getCell(sh, base + 1, 1).setCellValue("Заводские номера: " + String.join("; ", entry.getValue()) + ";");
            getCell(sh, base + 2, 1).setCellValue("Количество:  " + entry.getValue().size() + " - " + entry.getKey().basis());
            groupIndex++;
        }
        int usedLast = groupIndex == 0 ? 1 : 2 + (groupIndex - 1) * 5 + 2;
        for (int r = 2; r <= sh.getLastRowNum(); r++) {
            if (r <= usedLast) continue;
            Row row = sh.getRow(r);
            if (row != null) for (Cell cell : row) cell.setBlank();
        }
        wb.setActiveSheet(wb.getSheetIndex(sh));
        removeOtherSheets(wb, sh);
        // Печатать только фактически заполненную область: столбцы A-C включительно.
        int sheetIndex = wb.getSheetIndex(sh);
        wb.setPrintArea(sheetIndex, 0, Math.max(0, usedLast), 0, 2);
        sh.setFitToPage(true);
        sh.getPrintSetup().setFitWidth((short) 1);
        sh.getPrintSetup().setFitHeight((short) 0);
    }

    private static void copyImportBlockStyleIfNeeded(Sheet sh, int base) {
        for (int offset = 0; offset < 3; offset++) {
            int targetIndex = base + offset;
            Row target = sh.getRow(targetIndex);
            boolean existed = target != null;
            if (target == null) target = sh.createRow(targetIndex);
            if (existed) continue;
            int sourceIndex = 2 + offset;
            Row source = sh.getRow(sourceIndex);
            if (source != null) {
                target.setHeight(source.getHeight());
                for (int c = 0; c <= 2; c++) {
                    Cell src = source.getCell(c);
                    if (src != null) getCell(target, c).setCellStyle(src.getCellStyle());
                }
            }
        }
    }

    /** Дефектные ярлыки: каждый прибор — отдельный блок на одном общем листе. */
    private static void fillDefects(XSSFWorkbook wb, List<DeviceData> devices) throws IOException {
        Sheet sh = wb.getSheet("Дефектный ярлык");
        if (sh == null) throw new IOException("В шаблоне отсутствует лист «Дефектный ярлык»");

        final int templateRows = 19;
        final int blockHeight = 20; // 19 строк ярлыка + одна пустая строка между ярлыками
        final int templateMergedCount = sh.getNumMergedRegions();
        List<CellRangeAddress> merged = new ArrayList<>();
        for (int i = 0; i < templateMergedCount; i++) {
            CellRangeAddress region = sh.getMergedRegion(i);
            if (region.getFirstRow() < templateRows && region.getLastRow() < templateRows) {
                merged.add(region.copy());
            }
        }

        // Копируем исходный шаблон вниз на том же листе: никаких отдельных листов.
        for (int deviceIndex = 1; deviceIndex < devices.size(); deviceIndex++) {
            int offset = deviceIndex * blockHeight;
            for (int r = 0; r < templateRows; r++) {
                Row source = sh.getRow(r);
                if (source == null) continue;
                Row target = sh.getRow(r + offset);
                if (target == null) target = sh.createRow(r + offset);
                target.setHeight(source.getHeight());
                target.setZeroHeight(source.getZeroHeight());
                for (int c = source.getFirstCellNum(); c >= 0 && c < source.getLastCellNum(); c++) {
                    Cell from = source.getCell(c);
                    if (from == null) continue;
                    Cell to = target.getCell(c);
                    if (to == null) to = target.createCell(c, from.getCellType());
                    to.setCellStyle(from.getCellStyle());
                    switch (from.getCellType()) {
                        case STRING -> to.setCellValue(from.getStringCellValue());
                        case NUMERIC -> to.setCellValue(from.getNumericCellValue());
                        case BOOLEAN -> to.setCellValue(from.getBooleanCellValue());
                        case FORMULA -> to.setCellFormula(from.getCellFormula());
                        case ERROR -> to.setCellErrorValue(from.getErrorCellValue());
                        case BLANK -> to.setBlank();
                        default -> { }
                    }
                }
            }
            for (CellRangeAddress region : merged) {
                CellRangeAddress shifted = region.copy();
                shifted.setFirstRow(region.getFirstRow() + offset);
                shifted.setLastRow(region.getLastRow() + offset);
                // Смещённые диапазоны повторяют исходные объединения и не пересекаются
                // с предыдущими блоками; пропускаем дорогую проверку пересечений POI.
                sh.addMergedRegionUnsafe(shifted);
            }
        }

        for (int i = 0; i < devices.size(); i++) {
            DeviceData d = devices.get(i);
            int offset = i * blockHeight;
            getCell(sh, 5 + offset, 4).setCellValue(d.sensor()); // E6:J6
            getCell(sh, 7 + offset, 2).setCellValue(d.serial()); // C8:J8
            getCell(sh, 16 + offset, 4).setCellValue("А.В.Ерыгин");
            getCell(sh, 16 + offset, 9).setCellValue(LocalDate.now().format(DATE));
        }

        // Оставляем один лист с ярлыками, расположенными вертикально один за другим.
        removeOtherSheets(wb, sh);
        int sheetIndex = wb.getSheetIndex(sh);
        int lastRow = Math.max(18, devices.size() * blockHeight - 2);
        wb.setPrintArea(sheetIndex, 0, lastRow, 0, 18);

        // Печатные разрывы как в приложенном образце: после каждых двух ярлыков.
        for (int rowBreak : sh.getRowBreaks()) sh.removeRowBreak(rowBreak);
        for (int i = 1; i < devices.size(); i++) {
            if (i % 2 == 0) sh.setRowBreak(i * blockHeight - 1);
        }
        for (int colBreak : sh.getColumnBreaks()) sh.removeColumnBreak(colBreak);

        sh.setFitToPage(true);
        sh.getPrintSetup().setFitWidth((short) 1);
        sh.getPrintSetup().setFitHeight((short) 0);
    }

    /** Манометры определяются по заполненному полю «Красная черта». */
    private static void fillManometers(XSSFWorkbook wb, List<DeviceData> devices) throws IOException {
        Sheet sh = wb.getSheet("Манометры на ввоз");
        if (sh == null) throw new IOException("В шаблоне отсутствует лист «Манометры на ввоз»");
        List<DeviceData> selected = devices.stream().filter(DeviceData::isManometer).toList();
        if (selected.isEmpty()) throw new IOException("В выбранном перемещении нет манометров");

        getCell(sh, 0, 1).setCellValue(LocalDate.now().format(DATE));
        int rowIndex = 5;
        int number = 1;
        for (DeviceData d : selected) {
            Row row = ensureManometerRow(sh, rowIndex);
            set(row, 0, number++);
            set(row, 1, "Манометр");
            set(row, 2, d.sensor());
            set(row, 3, d.serial());
            set(row, 4, d.range());
            set(row, 5, d.redLine());
            set(row, 6, d.operation());
            rowIndex++;
        }
        for (int r = rowIndex; r <= sh.getLastRowNum(); r++) {
            Row row = sh.getRow(r);
            if (row != null) for (Cell cell : row) cell.setBlank();
        }
        removeOtherSheets(wb, sh);
        wb.setPrintArea(wb.getSheetIndex(sh), 0, Math.max(5, rowIndex - 1), 0, 6);
        wb.setActiveSheet(wb.getSheetIndex(sh));
    }

    private static Row ensureManometerRow(Sheet sh, int rowIndex) {
        Row row = sh.getRow(rowIndex);
        if (row != null) return row;
        row = sh.createRow(rowIndex);
        Row source = sh.getRow(Math.min(38, Math.max(5, rowIndex - 1)));
        if (source == null) source = sh.getRow(5);
        if (source != null) {
            row.setHeight(source.getHeight());
            for (int c = 0; c < 7; c++) {
                Cell src = source.getCell(c);
                if (src != null) getCell(row, c).setCellStyle(src.getCellStyle());
            }
        }
        return row;
    }

    private static void removeOtherSheets(XSSFWorkbook wb, Sheet keep) {
        int keepIndex = wb.getSheetIndex(keep);
        for (int i = wb.getNumberOfSheets() - 1; i >= 0; i--) if (i != keepIndex) wb.removeSheetAt(i);
        wb.setActiveSheet(0);
    }

    private static String safeSheetName(String name) {
        return name.length() > 31 ? name.substring(0, 31) : name;
    }

    private static int countRows(XSSFWorkbook wb) {
        int total = 0;
        for (int i = 0; i < wb.getNumberOfSheets(); i++) total += wb.getSheetAt(i).getPhysicalNumberOfRows();
        return total;
    }

    private static void logStage(String type, String stage, long started, String extra) {
        System.out.printf(Locale.ROOT, "[Excel этап] %s | %s: %.1f мс%s%n", type, stage,
                (System.nanoTime() - started) / 1_000_000.0, extra.isBlank() ? "" : " | " + extra);
        logMemory(type, stage);
    }

    private static void logMemory(String type, String stage) {
        Runtime r = Runtime.getRuntime();
        long used = r.totalMemory() - r.freeMemory();
        System.out.printf(Locale.ROOT, "[RAM этап] %s | %s | used=%.1f MB, committed=%.1f MB, max=%.1f MB%n",
                type, stage, used / 1048576.0, r.totalMemory() / 1048576.0, r.maxMemory() / 1048576.0);
    }

    private static Cell getCell(Sheet sheet, int rowIndex, int colIndex) {
        Row row = sheet.getRow(rowIndex);
        if (row == null) row = sheet.createRow(rowIndex);
        return getCell(row, colIndex);
    }

    private static Cell getCell(Row row, int colIndex) {
        Cell cell = row.getCell(colIndex);
        return cell == null ? row.createCell(colIndex) : cell;
    }

    private static void set(Row row, int col, String value) { getCell(row, col).setCellValue(value == null ? "" : value); }
    private static void set(Row row, int col, int value) { getCell(row, col).setCellValue(value); }

    private static String first(JSONObject obj, String... keys) {
        for (String key : keys) {
            Object value = obj.opt(key);
            if (value != null && value != JSONObject.NULL) {
                String text = String.valueOf(value).trim();
                if (!text.isBlank()) return text;
            }
        }
        return "";
    }

    private static String appendUnit(String value, String unit) {
        if (value == null || value.isBlank()) return "";
        if (unit == null || unit.isBlank() || value.toLowerCase(Locale.ROOT).contains(unit.toLowerCase(Locale.ROOT))) return value;
        return value + " " + unit;
    }

    private static String clean(String value) { return value == null ? "" : value.trim(); }
}



