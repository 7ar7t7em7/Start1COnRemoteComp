package aaaStart1COnRemoteComp;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * CSV-журнал наблюдения за процессами 1С (для накопления статистики по
 * зависаниям). Пишется в {@code <база>\Logs\hangwatch_ГГГГ-ММ-ДД.csv}.
 *
 * <p>Формат — CSV с разделителем «;» и BOM (удобно открывать в Excel).
 */
public final class ProcessWatchLog {

    private static final Object LOCK = new Object();
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private ProcessWatchLog() {
    }

    /**
     * Добавляет строку наблюдения.
     *
     * @param state     START / PID / WAIT_PID / SAMPLE / STALL / KILL / STOP / GONE
     * @param subject   ПБ, для которой ведётся наблюдение
     * @param host      компьютер, где работает 1С
     * @param stage     этап обмена
     * @param pid       PID процесса 1С (-1, если ещё не найден)
     * @param elapsedMs сколько прошло с начала операции
     * @param logSize   размер лог-файла 1С в байтах
     * @param metrics   снимок процесса (может быть null)
     * @param note      примечание
     */
    public static void write(String state, ServerInfo subject, ServerInfo host, String stage,
            long pid, long elapsedMs, long logSize, ServerProcessHelper.ProcessMetrics metrics,
            String note) {
        if (subject == null) {
            return;
        }
        synchronized (LOCK) {
            try {
                Path dir = AppPaths.logs();
                Files.createDirectories(dir);
                Path file = dir.resolve("hangwatch_" + DAY.format(LocalDateTime.now()) + ".csv");
                boolean newFile = !Files.exists(file);

                try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                    if (newFile) {
                        writer.write('\uFEFF');
                        writer.write("time;state;db;pb;host;stage;pid;elapsed_s;log_size;"
                                + "cpu_s;working_set;pagefile;threads;handles;read_bytes;write_bytes;note");
                        writer.newLine();
                    }
                    writer.write(TIME.format(LocalDateTime.now()));
                    writer.write(';');
                    writer.write(csv(state));
                    writer.write(';');
                    writer.write(csv(subject.getDbSign() == null ? "" : subject.getDbSign().trim()));
                    writer.write(';');
                    writer.write(csv(subject.getName()));
                    writer.write(';');
                    writer.write(csv(host == null ? "" : host.getName()));
                    writer.write(';');
                    writer.write(csv(stage));
                    writer.write(';');
                    writer.write(pid > 0 ? Long.toString(pid) : "");
                    writer.write(';');
                    writer.write(String.format(Locale.ROOT, "%.1f", elapsedMs / 1000.0));
                    writer.write(';');
                    writer.write(logSize >= 0 ? Long.toString(logSize) : "");
                    writer.write(';');
                    if (metrics != null) {
                        writer.write(String.format(Locale.ROOT, "%.1f", metrics.cpu100ns / 10_000_000.0));
                        writer.write(';');
                        writer.write(Long.toString(metrics.workingSet));
                        writer.write(';');
                        writer.write(Long.toString(metrics.pageFileUsage));
                        writer.write(';');
                        writer.write(Integer.toString(metrics.threads));
                        writer.write(';');
                        writer.write(Integer.toString(metrics.handles));
                        writer.write(';');
                        writer.write(Long.toString(metrics.readBytes));
                        writer.write(';');
                        writer.write(Long.toString(metrics.writeBytes));
                    } else {
                        writer.write(";;;;;;");
                    }
                    writer.write(';');
                    writer.write(csv(note));
                    writer.newLine();
                }
            } catch (Exception e) {
                System.err.println("Не удалось записать hangwatch: " + e.getMessage());
            }
        }
    }

    private static String csv(String value) {
        if (value == null) {
            return "";
        }
        return value.replace('\r', ' ').replace('\n', ' ').replace(';', ',');
    }
}
