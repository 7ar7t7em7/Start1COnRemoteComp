package aaaStart1COnRemoteComp;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.Stack;

import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;

/**
 * Журнал приложения.
 *
 * <p>Одна запись ({@link LogEntry}) содержит вид ({@link LogCategory}), уровень,
 * базу, ID операции, сообщение и детали. В файл {@code app_ГГГГ-ММ-ДД.log}
 * пишутся все виды; в окно — только ОПЕРАЦИЯ, РЕЗУЛЬТАТ, ПРОБЛЕМА и любые
 * WARN/ERROR. Формат файла — прежний текстовый, одна строка на запись;
 * детали добавляются в конце строки после {@code " | "}.
 */
public class AppLogger {

    private static final String LOG_DIR = AppPaths.logs().toString();
    private static final SimpleDateFormat DATE_FORMAT = new SimpleDateFormat("yyyy-MM-dd");
    private static final SimpleDateFormat TIME_FORMAT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_LOG_LINES = 1000;

    private static final ThreadLocal<String> contextDbSign = new ThreadLocal<>();
    private static final ThreadLocal<Stack<String>> opIdStack = ThreadLocal.withInitial(Stack::new);

    private static final ObservableList<LogEntry> uiLogData = FXCollections.observableArrayList();

    public enum Level {
        INFO, WARN, ERROR
    }

    public static void setContextDbSign(String sign) {
        contextDbSign.set(sign);
    }

    public static void clearContextDbSign() {
        contextDbSign.remove();
    }

    public static String getContextDbSign() {
        return contextDbSign.get();
    }

    public static void pushOperationId(String id) {
        opIdStack.get().push(id);
    }

    public static void popOperationId() {
        Stack<String> stack = opIdStack.get();
        if (!stack.isEmpty())
            stack.pop();
    }

    /** Возвращает полный префикс ID (например, [UP-123-DC-45]) */
    private static String getCurrentOpIdPrefix() {
        Stack<String> stack = opIdStack.get();
        if (stack.isEmpty())
            return "";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < stack.size(); i++) {
            if (i > 0)
                sb.append("-");
            sb.append(stack.get(i));
        }
        sb.append("] ");
        return sb.toString();
    }

    /** Возвращает корневой ID операции (например, "UP-123") */
    private static String getRootOpId() {
        Stack<String> stack = opIdStack.get();
        return stack.isEmpty() ? "" : stack.firstElement();
    }

    /** Полный ID операции без скобок (например, "UP-123-DC-45"). */
    private static String getFullOpId() {
        String prefix = getCurrentOpIdPrefix();
        return prefix.replace("[", "").replace("]", "").trim();
    }

    // ==== Виды сообщений ====

    public static void operation(String message) {
        log(LogCategory.OPERATION, Level.INFO, message, null);
    }

    public static void result(String message) {
        log(LogCategory.RESULT, Level.INFO, message, null);
    }

    public static void result(String message, long durationMs) {
        log(LogCategory.RESULT, Level.INFO, message, null, durationMs);
    }

    public static void problem(String message) {
        log(LogCategory.PROBLEM, Level.WARN, message, null);
    }

    public static void progress(String message) {
        log(LogCategory.PROGRESS, Level.INFO, message, null);
    }

    public static void diagnostic(String message) {
        log(LogCategory.DIAGNOSTIC, Level.INFO, message, null);
    }

    public static void oneC(String message) {
        log(LogCategory.ONEC, Level.INFO, message, null);
    }

    public static void service(String message) {
        log(LogCategory.SERVICE, Level.INFO, message, null);
    }

    public static void milestone(String message) {
        log(LogCategory.OPERATION, Level.INFO, message, null);
    }

    public static void info(String message) {
        log(LogCategory.DIAGNOSTIC, Level.INFO, message, null);
    }

    public static void warn(String message) {
        log(LogCategory.PROBLEM, Level.WARN, message, null);
    }

    public static void error(String message) {
        log(LogCategory.PROBLEM, Level.ERROR, message, null);
    }

    public static void error(String message, Throwable t) {
        log(LogCategory.PROBLEM, Level.ERROR, message + ": " + t.getMessage(), null);
        t.printStackTrace();
    }

    // ==== Основная запись ====

    public static void log(LogCategory category, Level level, String message, String details) {
        log(category, level, message, details, 0);
    }

    public static void log(LogCategory category, Level level, String message, String details,
            long durationMs) {
        log(category, level, null, message, details, durationMs);
    }

    /** Запись с явным контекстом; {@code null} — взять текущий ThreadLocal. */
    public static void log(LogCategory category, Level level, LogContext context,
            String message, String details) {
        log(category, level, context, message, details, 0);
    }

    public static synchronized void log(LogCategory category, Level level, LogContext context,
            String message, String details, long durationMs) {
        String time = TIME_FORMAT.format(new Date());
        String dbSign = context != null ? context.getDbSign() : contextDbSign.get();
        if (dbSign != null) {
            dbSign = dbSign.trim();
            if (dbSign.isEmpty()) dbSign = null;
        }
        String rootOp = context != null ? context.getRootOpId() : getRootOpId();
        String fullOp = context != null ? context.getFullOpId() : getFullOpId();
        String opPrefix = fullOp == null || fullOp.isEmpty() ? "" : "[" + fullOp + "] ";

        String flatMessage = oneLine(message);
        String flatDetails = details == null || details.isBlank() ? null : oneLine(details);

        String prefix = "[" + time + "] " + opPrefix;
        if (dbSign != null) prefix += "[" + dbSign + "] ";
        prefix += "[" + level + "] ";

        String fileLine = prefix + flatMessage;
        if (flatDetails != null) {
            fileLine += " | " + flatDetails;
        }

        // 1. Консоль
        if (level == Level.ERROR)
            System.err.println(fileLine);
        else
            System.out.println(fileLine);

        // 2. Окно: в таблицу попадают все записи, видимость решает фильтр
        LogEntry entry = new LogEntry(LocalDateTime.now(), flatMessage, flatDetails,
                rootOp, fullOp, dbSign, level, category, null, durationMs);
        appendUi(entry);

        // 3. Файл
        try {
            File dir = new File(LOG_DIR);
            if (!dir.exists())
                dir.mkdirs();
            File logFile = new File(dir, "app_" + DATE_FORMAT.format(new Date()) + ".log");
            try (BufferedWriter writer = new BufferedWriter(new FileWriter(logFile, true))) {
                writer.write(fileLine);
                writer.newLine();
            }
        } catch (IOException e) {
            System.err.println("Не удалось записать в лог: " + e.getMessage());
        }
    }

    /** Убирает переводы строк: запись должна быть одной строкой. */
    private static String oneLine(String text) {
        if (text == null) return "";
        return text.replace("\r\n", " | ").replace("\n", " | ").replace("\r", " ");
    }

    private static void appendUi(LogEntry entry) {
        Runnable add = () -> {
            uiLogData.add(entry);
            if (uiLogData.size() > MAX_LOG_LINES) {
                uiLogData.remove(0, uiLogData.size() - MAX_LOG_LINES);
            }
        };
        try {
            Platform.runLater(add);
        } catch (IllegalStateException e) {
            add.run();
        }
    }

    public static ObservableList<LogEntry> getUiLogData() {
        return uiLogData;
    }

    /** Текущий файл журнала приложения (для кнопки «Открыть лог»). */
    public static File currentLogFile() {
        return new File(LOG_DIR, "app_" + java.time.LocalDate.now() + ".log");
    }
}
