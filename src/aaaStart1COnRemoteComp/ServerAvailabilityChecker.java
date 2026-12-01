package aaaStart1COnRemoteComp;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.util.concurrent.TimeUnit;

/**
 * Проверка доступности сервера по ICMP.
 * Шлём 4 пакета с таймаутом 1 с; сервер считается доступным,
 * если получено не менее 2 ответов (устойчиво к потерям на филиалах).
 */
public final class ServerAvailabilityChecker {

    private static final int PING_COUNT      = 4;
    private static final int PING_TIMEOUT_MS = 1000;
    private static final int MIN_SUCCESS     = 2;
    private static final long PROCESS_WAIT_SECONDS = 10;

    private ServerAvailabilityChecker() {}

        // --- Ручная проверка (UI, диалоги, "проверить сейчас") ---
        /** 4 пакета, порог 2. Для кнопки «Проверить» и разовых действий. */
        public static boolean isAvailableThorough(ServerInfo server) {
            return ping(server == null ? null : server.getIp(), 4, 1000, 2);
        }
        public static boolean isAvailableThorough(String host) {
            return ping(host, 4, 1000, 2);
        }

        // --- Быстрая проверка внутри цикла обмена ---
        /** 1 пакет. Для «мелких» проверок между этапами. */
        public static boolean isAvailable(ServerInfo server) {
            return ping(server == null ? null : server.getIp(), 1, 1000, 1);
        }
        public static boolean isAvailable(String host) {
            return ping(host, 1, 1000, 1);
        }

    /** Считает строки успешного ответа. RU и EN локали. */
    private static int countReplies(String output) {
        int ok = 0;
        for (String line : output.split("\\R")) {
            String l = line.toLowerCase();
            if ((l.startsWith("ответ от") || l.startsWith("reply from"))
                    && l.contains("ttl=")) {
                ok++;
            }
        }
        return ok;
    }
    
    private static boolean ping(String host, int count, int timeoutMs, int minSuccess) {
        if (host == null || host.isBlank()) return false;

        Process p = null;
        try {
            p = new ProcessBuilder("ping", "-n", String.valueOf(count),
                    "-w", String.valueOf(timeoutMs), host)
                .redirectErrorStream(true).start();

            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), Charset.defaultCharset()))) {
                String line;
                while ((line = r.readLine()) != null) out.append(line).append('\n');
            }

            long waitSec = Math.max(3, (long) count * timeoutMs / 1000 + 3);
            if (!p.waitFor(waitSec, TimeUnit.SECONDS)) {
                AppLogger.warn("Ping " + host + ": не завершился за " + waitSec + " с");
                return false;
            }
            if (p.exitValue() == 0) return true;          // все пакеты прошли
            return countReplies(out.toString()) >= minSuccess;
        } catch (Exception e) {
            AppLogger.warn("Ping " + host + " не выполнен: " + e.getMessage());
            return false;
        } finally {
            if (p != null && p.isAlive()) p.destroyForcibly();
        }
    }
}