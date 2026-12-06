package aaaStart1COnRemoteComp;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Отдельный журнал проблем обмена: пишется в дневной файл
 * {@code D:\ae\Logs\problems_ГГГГ-ММ-ДД.log}.
 *
 * <p>Используется для событий, которые должен увидеть ответственный:
 * зависания 1С, блокировка базы, отказ от запуска из-за занятого
 * конфигуратора. Не заменяет обычный журнал приложения, а дополняет его.
 */
public final class ProblemLog {

    private static final Path DIR = Paths.get("D:\\ae\\Logs");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Object LOCK = new Object();

    private ProblemLog() {
    }

    /** Записывает событие в problems.log и дублирует его в журнал приложения. */
    public static void write(String category, ServerInfo server, String message) {
        String who = "";
        if (server != null) {
            who = " «" + server.getName() + "»";
            if (server.getIp() != null && !server.getIp().isBlank()) {
                who += " (" + server.getIp() + ")";
            }
        } else {
            who = " ";
        }

        String line = "[" + LocalDateTime.now().format(TIME) + "] ["
                + (category == null ? "ПРОБЛЕМА" : category) + "]" + who + " " + message;

        synchronized (LOCK) {
            try {
                Files.createDirectories(DIR);
                Path file = DIR.resolve("problems_" + LocalDateTime.now().format(DAY) + ".log");
                try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                    writer.write(line);
                    writer.newLine();
                }
            } catch (Exception e) {
                System.err.println("Не удалось записать problems.log: " + e.getMessage());
            }
        }

        AppLogger.warn("ПРОБЛЕМА: " + line);
    }
}
