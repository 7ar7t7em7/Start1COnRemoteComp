package aaaStart1COnRemoteComp;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Записывает результаты сухого прогона в каталог {@code LogForDryTest}:
 * человекочитаемый журнал, CSV-таблицу событий и итоговую сводку.
 *
 * Пишет только внутрь своего каталога; ничего из проекта и D:\ae не меняет.
 */
public class DryRunReport implements AutoCloseable {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private final Path logPath;
    private final Path csvPath;
    private final Path summaryPath;
    private final LocalDateTime virtualStart;
    private final BufferedWriter logWriter;
    private final BufferedWriter csvWriter;

    public DryRunReport(DryRunSettings settings, LocalDateTime runStartedAt) throws IOException {
        Path dir = settings.getOutputDir().toAbsolutePath();
        Files.createDirectories(dir);
        String stamp = FILE_STAMP.format(runStartedAt);
        // Быстрые прогоны могут начаться в одну и ту же секунду — имена не должны совпадать.
        String nameStamp = stamp;
        for (int suffix = 2; anyResultExists(dir, nameStamp); suffix++) {
            nameStamp = stamp + "_" + suffix;
        }
        logPath = dir.resolve("dryrun_" + nameStamp + ".log");
        csvPath = dir.resolve("dryrun_" + nameStamp + ".csv");
        summaryPath = dir.resolve("summary_" + nameStamp + ".txt");
        virtualStart = settings.getVirtualStart();
        logWriter = Files.newBufferedWriter(logPath, StandardCharsets.UTF_8);
        csvWriter = Files.newBufferedWriter(csvPath, StandardCharsets.UTF_8);
        // BOM нужен, чтобы Excel открывал кириллицу в UTF-8 без ручной настройки.
        csvWriter.write('\uFEFF');
        csvWriter.write("virtual_time;offset_s;event;center;periphery;detail");
        csvWriter.newLine();
    }

    private static boolean anyResultExists(Path dir, String stamp) {
        return Files.exists(dir.resolve("dryrun_" + stamp + ".log"))
                || Files.exists(dir.resolve("dryrun_" + stamp + ".csv"))
                || Files.exists(dir.resolve("summary_" + stamp + ".txt"));
    }

    /** Строка журнала без события в CSV (заголовки, комментарии). */
    public void note(String text) throws IOException {
        logWriter.write(text);
        logWriter.newLine();
    }

    /** Пустая строка журнала. */
    public void blankLine() throws IOException {
        logWriter.newLine();
    }

    /** Записывает событие в журнал и CSV. */
    public void event(DryRunEvent event) throws IOException {
        String time = TIME_FORMAT.format(virtualStart.plusSeconds(event.offsetSeconds()));
        String title = title(event.kind());
        String who = participant(event.center(), event.periphery());
        String detail = event.detail() == null ? "" : event.detail();

        logWriter.write("[" + time + "] " + title);
        if (!who.isEmpty()) {
            logWriter.write(" — " + who);
        }
        if (!detail.isEmpty()) {
            logWriter.write(": " + detail);
        }
        logWriter.newLine();

        csvWriter.write(csvField(time) + ";"
                + event.offsetSeconds() + ";"
                + csvField(event.kind()) + ";"
                + csvField(event.center()) + ";"
                + csvField(event.periphery()) + ";"
                + csvField(detail));
        csvWriter.newLine();
    }

    /** Записывает итоговую сводку и возвращает путь к ней. */
    public Path writeSummary(String text) throws IOException {
        Files.writeString(summaryPath, text, StandardCharsets.UTF_8);
        return summaryPath;
    }

    public Path getLogPath() { return logPath; }
    public Path getCsvPath() { return csvPath; }
    public Path getSummaryPath() { return summaryPath; }

    @Override
    public void close() throws IOException {
        try {
            logWriter.close();
        } finally {
            csvWriter.close();
        }
    }

    private static String participant(String center, String periphery) {
        StringBuilder sb = new StringBuilder();
        if (center != null && !center.isBlank()) {
            sb.append("ЦБ «").append(center).append("»");
        }
        if (periphery != null && !periphery.isBlank()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append("ПБ «").append(periphery).append("»");
        }
        return sb.toString();
    }

    private static String title(String kind) {
        return switch (kind) {
            case "RUN_START" -> "СТАРТ ПРОГОНА";
            case "RUN_END" -> "КОНЕЦ ПРОГОНА";
            case "PB_DUE" -> "ПБ ГОТОВА К ОБМЕНУ";
            case "BATCH_OPEN" -> "БАТЧ ОТКРЫТ";
            case "BATCH_CLOSE" -> "БАТЧ ЗАКРЫТ";
            case "CENTER_UNLOAD_START" -> "ВЫГРУЗКА ЦБ НАЧАТА";
            case "CENTER_UNLOAD_END" -> "ВЫГРУЗКА ЦБ ЗАВЕРШЕНА";
            case "PB_LOAD_START" -> "ЗАГРУЗКА В ПБ НАЧАТА";
            case "PB_LOAD_END" -> "ЗАГРУЗКА В ПБ ЗАВЕРШЕНА";
            case "PB_UNLOAD_START" -> "ВЫГРУЗКА ПБ НАЧАТА";
            case "PB_UNLOAD_END" -> "ВЫГРУЗКА ПБ ЗАВЕРШЕНА";
            case "CENTER_LOAD_START" -> "ЗАГРУЗКА В ЦБ НАЧАТА";
            case "CENTER_LOAD_END" -> "ЗАГРУЗКА В ЦБ ЗАВЕРШЕНА";
            case "EXCHANGE_DONE" -> "ОБМЕН ЗАВЕРШЁН";
            default -> kind;
        };
    }

    private static String csvField(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        if (value.indexOf(';') < 0 && value.indexOf('"') < 0
                && value.indexOf('\n') < 0 && value.indexOf('\r') < 0) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }
}
