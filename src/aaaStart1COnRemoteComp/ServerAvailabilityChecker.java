package aaaStart1COnRemoteComp;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.util.concurrent.TimeUnit;

/**
 * Проверка доступности сервера по ICMP.
 *
 * <p>Сначала всегда короткая проверка: 1 пакет с таймаутом 1 с. Если ответа
 * нет — длинная: 6 пакетов с таймаутом 1 с, сервер считается доступным при
 * не менее чем 4 ответах (устойчиво к потерям на филиалах). Так обычный обмен
 * не платит за 6 пакетов, а случайно потерянный первый пакет не отменяет
 * операцию.
 */
public final class ServerAvailabilityChecker {

    /** Короткая проверка: один пакет. */
    private static final int SHORT_COUNT        = 1;
    private static final int SHORT_TIMEOUT_MS   = 1000;
    private static final int SHORT_MIN_SUCCESS  = 1;
    /** Длинная проверка: если короткая не получила ответа; успех — 4 из 6. */
    private static final int LONG_COUNT         = 6;
    private static final int LONG_TIMEOUT_MS    = 1000;
    private static final int LONG_MIN_SUCCESS   = 4;
    private static final long PROCESS_WAIT_SECONDS = 10;

    private ServerAvailabilityChecker() {}

    /**
     * Ручная проверка (UI, диалоги, «проверить сейчас»): короткая, при
     * неудаче — длинная.
     */
    public static boolean isAvailableThorough(ServerInfo server) {
        return check(server == null ? null : server.getIp());
    }
    public static boolean isAvailableThorough(String host) {
        return check(host);
    }

    /** Проверка внутри цикла обмена: короткая, при неудаче — длинная. */
    public static boolean isAvailable(ServerInfo server) {
        return check(server == null ? null : server.getIp());
    }
    public static boolean isAvailable(String host) {
        return check(host);
    }

    /**
     * Короткая проверка, затем длинная. Пишет в журнал только переход к
     * длинной проверке: один потерянный пакет — обычное дело на филиалах.
     */
    private static boolean check(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        if (ping(host, SHORT_COUNT, SHORT_TIMEOUT_MS, SHORT_MIN_SUCCESS)) {
            return true;
        }
        AppLogger.info("Ping " + host + ": короткая проверка без ответа, повторяем "
                + LONG_COUNT + " пакетами.");
        return ping(host, LONG_COUNT, LONG_TIMEOUT_MS, LONG_MIN_SUCCESS);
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
