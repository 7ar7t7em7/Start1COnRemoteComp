package aaaStart1COnRemoteComp;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Собирает метки времени этапа обмена и печатает сводку. */
public class StageTimer {

    /** Все таймеры текущей операции, чтобы напечатать сводку в порядке этапов. */
    private static final List<StageTimer> registry = new ArrayList<>();

    private final String title;
    private final int stageNo;
    private final Map<String, Long> marks = new LinkedHashMap<>();

    public StageTimer(String title) { this(0, title); }

    public StageTimer(int stageNo, String title) {
        this.stageNo = stageNo;
        this.title = title;
        registry.add(this);
    }

    public static void resetRegistry() { registry.clear(); }

    public void mark(String name) { markAt(name, System.currentTimeMillis()); }

    /** Метка из чужого источника времени (например, из ExecutionResult); 0 — пропускается. */
    public void markAt(String name, long epochMillis) {
        if (epochMillis <= 0) return;
        marks.putIfAbsent(name, epochMillis);
    }

    public long startedAt()  { return marks.isEmpty() ? 0 : marks.values().iterator().next(); }
    public long finishedAt() { long v = 0; for (long x : marks.values()) v = x; return v; }

    /** Одна строка результата: действие, статус, размер (если есть) и длительность. */
    public String resultText(String label, boolean success) {
        return resultText(label, success, 0);
    }

    public String resultText(String label, boolean success, long sizeBytes) {
        StringBuilder sb = new StringBuilder(label)
                .append(" — ").append(success ? "успешно" : "ошибка");
        if (success && sizeBytes > 0) {
            sb.append(", ").append(kb(sizeBytes)).append(" КБ");
        }
        sb.append(", ").append(secondsText()).append(" с");
        return sb.toString();
    }

    private String secondsText() {
        return String.valueOf(Math.max(0, Math.round(durationSeconds())));
    }

    private static long kb(long bytes) {
        return Math.max(1, Math.round(bytes / 1024.0));
    }

    private double durationSeconds() {
        if (marks.isEmpty()) return 0;
        return (finishedAt() - startedAt()) / 1000.0;
    }

    /** Сводка в порядке нумерации этапов, а не в порядке вложенности вызовов. */
    public static void reportAll(String label, boolean success) {
        List<StageTimer> sorted = new ArrayList<>(registry);
        sorted.sort(Comparator.comparingInt(t -> t.stageNo));
        long start = Long.MAX_VALUE;
        long end = 0;
        for (StageTimer t : sorted) {
            if (t.marks.isEmpty()) continue;
            start = Math.min(start, t.startedAt());
            end = Math.max(end, t.finishedAt());
        }
        String status = success ? "успешно" : "ошибка";
        if (start == Long.MAX_VALUE) {
            AppLogger.result(label + " — " + status + ", нет данных");
        } else {
            long seconds = Math.max(0, Math.round((end - start) / 1000.0));
            AppLogger.result(label + " — " + status + ", " + seconds + " с");
        }
    }

    public static String hhmmss(long epochMillis) {
        if (epochMillis <= 0) return "--:--:--";
        return java.time.LocalTime.from(
                java.time.Instant.ofEpochMilli(epochMillis)
                        .atZone(java.time.ZoneId.systemDefault()))
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"));
    }
}