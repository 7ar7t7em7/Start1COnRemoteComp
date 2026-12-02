package aaaStart1COnRemoteComp;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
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

    /** Подробный блок по этапу — печатается на месте, когда этап закончился. */
    public String summary() {
        if (marks.isEmpty()) return "Этап " + title + ": меток нет";

        StringBuilder sb = new StringBuilder("Этап " + title + " — тайминг:");
        String prev = null;
        for (Map.Entry<String, Long> e : marks.entrySet()) {
            sb.append("\n   ").append(String.format("%-34s", e.getKey())).append(hhmmss(e.getValue()));
            if (prev != null) {
                sb.append(String.format("   +%.1f с", (e.getValue() - marks.get(prev)) / 1000.0));
            }
            prev = e.getKey();
        }
        sb.append("\n   ").append(String.format("%-34s", "ИТОГО"))
          .append(String.format("%.1f с", (finishedAt() - startedAt()) / 1000.0));
        return sb.toString();
    }

    /** Одна строка для итоговой сводки: номер, название, длительность, интервал. */
    public String oneLine() {
        String label = (stageNo > 0 ? stageNo + "/4 " : "") + title;
        if (marks.isEmpty()) return String.format("%-46s без меток", label);
        return String.format("%-46s %6.1f с   %s → %s", label,
                (finishedAt() - startedAt()) / 1000.0, hhmmss(startedAt()), hhmmss(finishedAt()));
    }

    /** Сводка в порядке нумерации этапов, а не в порядке вложенности вызовов. */
    public static void reportAll(String header) {
        List<StageTimer> sorted = new ArrayList<>(registry);
        sorted.sort(Comparator.comparingInt(t -> t.stageNo));
        StringBuilder sb = new StringBuilder(header);
        for (StageTimer t : sorted) sb.append("\n   ").append(t.oneLine());
        AppLogger.milestone(sb.toString());
    }

    public static String hhmmss(long epochMillis) {
        if (epochMillis <= 0) return "--:--:--";
        return new SimpleDateFormat("HH:mm:ss").format(new Date(epochMillis));
    }
}