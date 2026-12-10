package aaaStart1COnRemoteComp;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/** Одна запись журнала: данные для таблицы в окне и для копирования. */
public class LogEntry {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final LocalDateTime time;
    private final String text;
    private final String details;
    private final String rootOpId;
    private final String fullOpId;
    private final String dbSign;
    private final AppLogger.Level level;
    private final LogCategory category;
    private final String stage;
    private final long durationMs;

    public LogEntry(LocalDateTime time, String text, String details,
            String rootOpId, String fullOpId, String dbSign,
            AppLogger.Level level, LogCategory category, String stage, long durationMs) {
        this.time = time;
        this.text = text;
        this.details = details;
        this.rootOpId = rootOpId;
        this.fullOpId = fullOpId;
        this.dbSign = dbSign;
        this.level = level;
        this.category = category;
        this.stage = stage;
        this.durationMs = durationMs;
    }

    public LocalDateTime getTime() { return time; }
    public String getTimeText() { return time == null ? "" : TIME.format(time); }
    public String getText() { return text; }
    public String getDetails() { return details; }
    public String getRootOpId() { return rootOpId; }
    public String getFullOpId() { return fullOpId; }
    public String getDbSign() { return dbSign; }
    public AppLogger.Level getLevel() { return level; }
    public LogCategory getCategory() { return category; }
    public String getStage() { return stage; }
    public long getDurationMs() { return durationMs; }

    /** Одна строка для копирования из таблицы. */
    public String getDisplayLine() {
        String db = dbSign == null || dbSign.isBlank() ? "" : dbSign;
        String op = fullOpId == null || fullOpId.isBlank() ? "" : fullOpId;
        String msg = text == null ? "" : text;
        return getTimeText() + " | " + db + " | " + op + " | " + msg;
    }
}
