package aaaStart1COnRemoteComp;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/** Собирает метки времени этапа обмена и печатает сводку. */
public class StageTimer {

    private final String title;
    private final Map<String, Long> marks = new LinkedHashMap<>();

    public StageTimer(String title) { this.title = title; }

    public void mark(String name) { markAt(name, System.currentTimeMillis()); }

    /** Метка из чужого источника времени (например, из ExecutionResult); 0 — пропускается. */
    public void markAt(String name, long epochMillis) {
        if (epochMillis <= 0) return;
        marks.putIfAbsent(name, epochMillis);
    }

    public String summary() {
        if (marks.isEmpty()) return "Этап " + title + ": меток нет";

        StringBuilder sb = new StringBuilder("Этап " + title + " — тайминг:");
        String prev = null;
        for (Map.Entry<String, Long> e : marks.entrySet()) {
            sb.append("\n   ").append(String.format("%-24s", e.getKey())).append(hhmmss(e.getValue()));
            if (prev != null) {
                sb.append(String.format("   +%.1f с", (e.getValue() - marks.get(prev)) / 1000.0));
            }
            prev = e.getKey();
        }
        long first = marks.values().iterator().next();
        long last = 0;
        for (long v : marks.values()) last = v;
        sb.append("\n   ").append(String.format("%-24s", "ИТОГО"))
          .append(String.format("%.1f с", (last - first) / 1000.0));
        return sb.toString();
    }

    public static String hhmmss(long epochMillis) {
        if (epochMillis <= 0) return "--:--:--";
        return new SimpleDateFormat("HH:mm:ss").format(new Date(epochMillis));
    }
}