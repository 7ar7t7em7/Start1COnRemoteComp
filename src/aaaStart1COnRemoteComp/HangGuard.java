package aaaStart1COnRemoteComp;

import java.io.IOException;
import java.util.List;
import java.util.Set;

/**
 * Наблюдение за процессом 1С во время обмена.
 *
 * <p>Пилотные базы — SMP и XXX. Для них сторож запускается <b>до</b> запуска
 * 1С (поэтому работает и с WMI, и с PsExec), находит процесс по имени из
 * {@code program1CPath} и пути к базе, раз в 15 секунд пишет снимок в
 * {@code hangwatch_*.csv} и, если операция идёт больше 10 минут, завершает
 * процесс и блокирует ПБ до ручного снятия блокировки.
 */
public final class HangGuard {

    /** Базы, для которых включено наблюдение и жёсткий лимит. */
    private static final Set<String> MONITORED_DB_SIGNS = Set.of("SMP", "XXX");

    /** Жёсткий лимит операции: дольше — kill и блокировка ПБ. */
    private static final long KILL_AFTER_MS = 10 * 60 * 1000L;
    /** Период снятия метрик. */
    private static final long POLL_MS = 15_000L;
    /** Первая пауза после запуска, чтобы процесс успел появиться. */
    private static final long FIRST_DELAY_MS = 3_000L;

    private final ServerInfo processHost;
    private final ServerInfo subject;
    private final String stage;
    private final SmbFileTransfer transfer;
    private final String logShare;
    private final String logFileName;
    private final WmiBatRunner wmi;
    private final long startedAt;

    private volatile long pid = -1;
    private volatile long launcherPid = -1;
    private volatile boolean aborted;
    private volatile boolean killed;
    private volatile boolean finished;
    private volatile String message;
    private volatile WmiBatRunner.ProcessMetrics lastMetrics;
    private boolean noMatchLogged;
    private boolean noProcessLogged;
    private Thread thread;

    private HangGuard(ServerInfo processHost, ServerInfo subject, String stage,
            SmbFileTransfer transfer, String logShare, String logFileName) {
        this.processHost = processHost;
        this.subject = subject;
        this.stage = stage;
        this.transfer = transfer;
        this.logShare = logShare;
        this.logFileName = logFileName;
        this.startedAt = System.currentTimeMillis();
        this.wmi = new WmiBatRunner(processHost.getIp(), processHost.getSmbUser(),
                processHost.getSmbPassword(), 20);
    }

    /** Включено ли наблюдение для этой ПБ (SMP или XXX). */
    public static boolean isMonitored(ServerInfo server) {
        if (server == null || server.isCentral()) {
            return false;
        }
        String sign = server.getDbSign();
        return sign != null && MONITORED_DB_SIGNS.contains(sign.trim().toUpperCase());
    }

    /**
     * Проверяет, не запущен ли уже конфигуратор этой базы. Возвращает текст
     * причины, если запущен, иначе {@code null}.
     */
    public static String checkNoRunning(ServerInfo processHost, ServerInfo subject) {
        if (!isMonitored(subject)) {
            return null;
        }
        String imageName = imageName(processHost);
        String basePath = normalizePath(processHost.getDatabasePath());
        if (imageName == null || basePath.isEmpty()) {
            return null;
        }
        try {
            WmiBatRunner wmi = new WmiBatRunner(processHost.getIp(), processHost.getSmbUser(),
                    processHost.getSmbPassword(), 20);
            for (WmiBatRunner.ProcessEntry entry : wmi.listProcesses(imageName)) {
                if (normalizePath(entry.commandLine).contains(basePath)) {
                    String reason = "конфигуратор уже запущен (PID " + entry.pid
                            + "), запуск новой операции отменён";
                    ProblemLog.write("ЗАНЯТО", subject, reason);
                    BlockedServers.block(subject, reason);
                    return reason;
                }
            }
        } catch (Exception e) {
            AppLogger.warn("Проверка процессов 1С на " + processHost.getIp()
                    + " не удалась: " + e.getMessage());
        }
        return null;
    }

    /** Запускает наблюдение; возвращает null, если ПБ не под наблюдением. */
    public static HangGuard start(ServerInfo processHost, ServerInfo subject, String stage,
            SmbFileTransfer transfer, String logShare, String logFileName) {
        if (!isMonitored(subject) || processHost == null || transfer == null) {
            return null;
        }
        HangGuard guard = new HangGuard(processHost, subject, stage, transfer, logShare, logFileName);
        guard.thread = new Thread(guard::loop, "HangGuard-" + subject.getDbSign().trim());
        guard.thread.setDaemon(true);
        guard.thread.start();
        AppLogger.info("HangGuard: наблюдение за «" + subject.getName() + "» (" + stage
                + ") на " + processHost.getName());
        ProcessWatchLog.write("START", subject, processHost, stage, -1, 0, -1, null, "");
        return guard;
    }

    public boolean isAborted() {
        return aborted;
    }

    public String getMessage() {
        return message;
    }

    /** PID процесса, который запустил 1С (cmd.exe/BAT). Помогает найти дочерний 1cv7s.exe. */
    public void attachLauncherPid(long launcherPid) {
        if (launcherPid > 0) {
            this.launcherPid = launcherPid;
            AppLogger.info("HangGuard: «" + subject.getName() + "» — PID запускающего процесса "
                    + launcherPid);
        }
    }

    /** Останавливает наблюдение (операция завершилась). */
    public void stop() {
        finished = true;
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void loop() {
        try {
            Thread.sleep(FIRST_DELAY_MS);
            while (!Thread.currentThread().isInterrupted() && !finished) {
                long elapsed = elapsed();
                if (pid <= 0) {
                    pid = resolvePid();
                    if (pid > 0) {
                        AppLogger.info("HangGuard: «" + subject.getName()
                                + "» — найден процесс 1С PID " + pid);
                        ProcessWatchLog.write("PID", subject, processHost, stage, pid,
                                elapsed, logSize(), null, "");
                    }
                }

                if (pid > 0) {
                    WmiBatRunner.ProcessMetrics metrics = null;
                    try {
                        metrics = wmi.getProcessMetrics(pid);
                    } catch (Exception e) {
                        AppLogger.warn("HangGuard: метрики PID " + pid + " не получены: "
                                + e.getMessage());
                    }
                    if (metrics == null) {
                        boolean alive = false;
                        try {
                            alive = wmi.isProcessAliveById(pid);
                        } catch (Exception e) {
                            AppLogger.warn("HangGuard: проверка PID " + pid + " не удалась: "
                                    + e.getMessage());
                        }
                        if (!alive) {
                            ProcessWatchLog.write("GONE", subject, processHost, stage, pid,
                                    elapsed, logSize(), null, "");
                            finished = true;
                            return;
                        }
                        ProcessWatchLog.write("SAMPLE", subject, processHost, stage, pid,
                                elapsed, logSize(), null, "метрики недоступны");
                    } else {
                        lastMetrics = metrics;
                        ProcessWatchLog.write("SAMPLE", subject, processHost, stage, pid,
                                elapsed, logSize(), metrics, "");
                    }
                    if (elapsed >= KILL_AFTER_MS) {
                        kill("операция «" + stage + "» идёт более "
                                + (KILL_AFTER_MS / 60000) + " минут");
                        return;
                    }
                } else {
                    ProcessWatchLog.write("WAIT_PID", subject, processHost, stage, -1,
                            elapsed, logSize(), null, "");
                    if (elapsed >= KILL_AFTER_MS) {
                        message = "процесс 1С не найден за " + (KILL_AFTER_MS / 60000) + " минут";
                        AppLogger.error("HangGuard: «" + subject.getName() + "» — " + message);
                        finished = true;
                        return;
                    }
                }
                Thread.sleep(POLL_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (!killed) {
                ProcessWatchLog.write("STOP", subject, processHost, stage, pid, elapsed(),
                        logSize(), lastMetrics, message == null ? "" : message);
            }
        }
    }

    private void kill(String reason) {
        killed = true;
        aborted = true;
        message = reason;
        AppLogger.error("HangGuard: «" + subject.getName() + "» — " + reason
                + "; завершаю процесс 1С PID " + pid);
        boolean terminated = false;
        try {
            terminated = wmi.terminateProcess(pid);
        } catch (Exception e) {
            AppLogger.error("HangGuard: не удалось завершить PID " + pid + ": " + e.getMessage());
        }
        AppLogger.error("HangGuard: завершение PID " + pid
                + (terminated ? " принято WMI" : " не подтверждено WMI"));
        BlockedServers.block(subject, reason + " (PID " + pid + ")");
        ProblemLog.write("ЗАВИСАНИЕ", subject, reason + " (PID " + pid + ")");
        ProcessWatchLog.write("KILL", subject, processHost, stage, pid, elapsed(),
                logSize(), lastMetrics, reason);
        finished = true;
    }

    private long resolvePid() {
        String imageName = imageName(processHost);
        String basePath = normalizePath(processHost.getDatabasePath());
        if (imageName == null || basePath.isEmpty()) {
            return -1;
        }
        try {
            // Сначала ищем 1cv7s.exe среди детей запустившего BAT cmd.exe.
            if (launcherPid > 0) {
                for (WmiBatRunner.ProcessEntry entry : wmi.listProcessesByParent(launcherPid)) {
                    if (normalizePath(entry.commandLine).contains(basePath)) {
                        return entry.pid;
                    }
                }
            }
            List<WmiBatRunner.ProcessEntry> processes = wmi.listProcesses(imageName);
            for (WmiBatRunner.ProcessEntry entry : processes) {
                if (normalizePath(entry.commandLine).contains(basePath)) {
                    return entry.pid;
                }
            }
            // Диагностика: почему не нашли.
            if (!processes.isEmpty() && !noMatchLogged) {
                noMatchLogged = true;
                String sample = processes.get(0).commandLine;
                if (sample != null && sample.length() > 300) {
                    sample = sample.substring(0, 300) + "...";
                }
                AppLogger.warn("HangGuard: процессы " + imageName + " найдены (" + processes.size()
                        + "), но ни один не совпал с базой '" + basePath + "'. Пример: " + sample);
            } else if (processes.isEmpty() && !noProcessLogged) {
                noProcessLogged = true;
                AppLogger.warn("HangGuard: WMI не вернул процессы " + imageName
                        + " на " + processHost.getName());
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            AppLogger.warn("HangGuard: поиск процесса 1С не удался: " + e.getMessage());
        }
        return -1;
    }

    private long logSize() {
        try {
            return transfer.getSize(logShare, logFileName);
        } catch (Exception e) {
            return -1;
        }
    }

    private long elapsed() {
        return System.currentTimeMillis() - startedAt;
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
        String result = value.trim().replace('/', '\\').toLowerCase();
        while (result.endsWith("\\")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
