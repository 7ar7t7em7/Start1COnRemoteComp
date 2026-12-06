package aaaStart1COnRemoteComp;

/**
 * Наблюдение за процессом 1С, запущенным для операции обмена.
 *
 * <p>Пилот: механизм включается только для ПБ «Симферополь Партнёр».
 * Признак зависания — процесс жив, лог-файл 0 байт и процессорное время
 * процесса не растёт в течение {@link #HANG_THRESHOLD_MS}. При зависании
 * процесс завершается, ПБ блокируется до ручного снятия блокировки,
 * событие пишется в {@code problems.log}.
 */
public final class HangGuard {

    /** Имя ПБ, для которой включён пилот. */
    public static final String PILOT_NAME = "Симферополь Партнер";

    private static final long HANG_THRESHOLD_MS = 10 * 60 * 1000L;
    private static final long POLL_MS = 15_000L;

    private final ServerInfo server;
    private final long pid;
    private final SmbFileTransfer transfer;
    private final String logShare;
    private final String logFileName;
    private final WmiBatRunner wmi;

    private volatile boolean aborted;
    private volatile boolean finished;
    private volatile String message;
    private volatile long lastCpu = -1;
    private volatile long idleSince;
    private Thread thread;

    private HangGuard(ServerInfo server, long pid, SmbFileTransfer transfer,
                      String logShare, String logFileName) {
        this.server = server;
        this.pid = pid;
        this.transfer = transfer;
        this.logShare = logShare;
        this.logFileName = logFileName;
        this.wmi = new WmiBatRunner(server.getIp(), server.getSmbUser(),
                server.getSmbPassword(), 20);
    }

    /** Включён ли страж для этой ПБ (пока пилот — только «Симферополь Партнёр»). */
    public static boolean isPilot(ServerInfo server) {
        return server != null
                && server.getName() != null
                && PILOT_NAME.equalsIgnoreCase(server.getName().trim());
    }

    /**
     * Проверяет, не запущен ли уже конфигуратор этой базы. Возвращает текст
     * причины, если запущен, иначе {@code null}. При ошибке WMI не блокирует
     * обмен (fail-open), но пишет предупреждение.
     */
    public static String checkNoRunning(ServerInfo server) {
        if (!isPilot(server)) {
            return null;
        }
        String imageName = imageName(server);
        if (imageName == null) {
            return null;
        }
        try {
            WmiBatRunner wmi = new WmiBatRunner(server.getIp(), server.getSmbUser(),
                    server.getSmbPassword(), 20);
            String basePath = normalizePath(server.getDatabasePath());
            if (basePath.isEmpty()) {
                return null;
            }
            for (WmiBatRunner.ProcessEntry entry : wmi.listProcesses(imageName)) {
                if (normalizePath(entry.commandLine).contains(basePath)) {
                    String reason = "конфигуратор уже запущен (PID " + entry.pid
                            + "), запуск новой операции отменён";
                    ProblemLog.write("ЗАНЯТО", server, reason);
                    BlockedServers.block(server, reason);
                    return reason;
                }
            }
        } catch (Exception e) {
            AppLogger.warn("Проверка процессов 1С на " + server.getIp()
                    + " не удалась: " + e.getMessage());
        }
        return null;
    }

    /** Запускает наблюдение; возвращает null, если страж для базы не включён. */
    public static HangGuard start(ServerInfo server, long pid, SmbFileTransfer transfer,
                                  String logShare, String logFileName) {
        if (!isPilot(server) || pid <= 0 || transfer == null) {
            return null;
        }
        HangGuard guard = new HangGuard(server, pid, transfer, logShare, logFileName);
        guard.thread = new Thread(guard::loop, "HangGuard-" + pid);
        guard.thread.setDaemon(true);
        guard.thread.start();
        AppLogger.info("HangGuard: наблюдаем за PID " + pid + " («" + server.getName() + "»)");
        return guard;
    }

    public boolean isAborted() {
        return aborted;
    }

    public String getMessage() {
        return message;
    }

    public boolean isFinished() {
        return finished;
    }

    /**
     * Ждёт завершения процесса или зависания. Возвращает true, если процесс
     * пришлось завершить.
     */
    public boolean waitForCompletion(long maxMs) {
        long deadline = System.currentTimeMillis() + maxMs;
        while (!finished && !aborted && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return aborted;
            }
        }
        return aborted;
    }

    public void stop() {
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void loop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                return;
            }
            try {
                long cpu = wmi.getProcessCpu100ns(pid);
                if (cpu < 0) {
                    finished = true;
                    return;
                }
                long now = System.currentTimeMillis();
                long logSize = logSize();
                if (cpu != lastCpu || logSize > 0) {
                    lastCpu = cpu;
                    idleSince = now;
                    continue;
                }
                if (idleSince == 0) {
                    idleSince = now;
                    continue;
                }
                if (now - idleSince >= HANG_THRESHOLD_MS) {
                    hang();
                    return;
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                AppLogger.warn("HangGuard: ошибка опроса PID " + pid + ": " + e.getMessage());
            }
        }
    }

    private long logSize() {
        try {
            return transfer.getSize(logShare, logFileName);
        } catch (Exception e) {
            return 0;
        }
    }

    private void hang() {
        String reason = "1С зависла (PID " + pid + ", лог 0 байт, нет роста CPU "
                + (HANG_THRESHOLD_MS / 60000) + " мин); процесс завершён, ПБ заблокирована";
        AppLogger.error("HangGuard: " + reason);
        try {
            boolean killed = wmi.terminateProcess(pid);
            AppLogger.error("HangGuard: завершение PID " + pid
                    + (killed ? " принято WMI" : " не подтверждено WMI"));
        } catch (Exception e) {
            AppLogger.error("HangGuard: не удалось завершить PID " + pid + ": " + e.getMessage());
        }
        message = reason;
        aborted = true;
        BlockedServers.block(server, reason);
        ProblemLog.write("ЗАВИСАНИЕ", server, reason);
    }

    private static String imageName(ServerInfo server) {
        String path = server.getProgram1CPath();
        if (path == null || path.isBlank()) {
            return null;
        }
        int slash = Math.max(path.lastIndexOf('\\'), path.lastIndexOf('/'));
        return slash < 0 ? path.trim() : path.substring(slash + 1).trim();
    }

    private static String normalizePath(String value) {
        if (value == null) {
            return "";
        }
        return value.trim().replace('/', '\\').toLowerCase();
    }
}
