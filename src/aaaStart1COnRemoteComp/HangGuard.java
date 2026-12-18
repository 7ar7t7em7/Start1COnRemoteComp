package aaaStart1COnRemoteComp;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * Наблюдение за процессом 1С во время обмена.
 *
 * <p>Включено для всех периферийных баз. Сторож запускается <b>до</b> запуска
 * 1С, находит только запущенный приложением конфигуратор по имени из
 * {@code program1CPath}, пути к базе и признаку запуска из
 * {@code aeparams_*.prm}, раз в 15 секунд пишет снимок в
 * {@code hangwatch_*.csv} и завершает процесс, если операция идёт больше
 * 5 минут (для этапов загрузки — лимит из карточки ПБ, по умолчанию 5,
 * максимум 11 минут) или если нет прогресса 120 секунд: не растут ни лог 1С,
 * ни процессорное время, ни счётчики ввода-вывода. Прогресс оценивается по
 * метрикам локального WMI на сервере (через VBScript-помощник и PsExec);
 * если они недоступны, работает только жёсткий лимит операции.
 * После kill ПБ блокируется до ручного снятия блокировки.
 */
public final class HangGuard {

    /**
     * Жёсткий лимит операции для выгрузки: дольше — kill и блокировка ПБ.
     * Для этапов загрузки используется значение из карточки ПБ.
     */
    private static final long DEFAULT_KILL_AFTER_MS = 5 * 60 * 1000L;
    /**
     * Нет прогресса дольше этого — kill раньше жёсткого лимита. Прогрессом
     * считается рост лога, CPU или счётчиков ввода-вывода. 120 секунд, а не
     * 90: при загрузке наблюдались паузы около 65 секунд, после которых
     * операция сама продолжалась.
     */
    private static final long NO_PROGRESS_MS = 120_000L;
    /** Предупреждение в журнал, когда прогресса нет дольше этого. */
    private static final long STALL_WARN_MS = 60_000L;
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
    private final ServerProcessHelper processHelper;
    private final long startedAt;
    /** Лимит операции этого запуска сторожа (для загрузки — из карточки ПБ). */
    private final long operationLimitMs;

    private volatile long pid = -1;
    private volatile boolean aborted;
    private volatile boolean killed;
    private volatile boolean finished;
    private volatile String message;
    private volatile ServerProcessHelper.ProcessMetrics lastMetrics;
    private boolean noMatchLogged;
    private boolean noProcessLogged;

    /** Предыдущий размер лога, CPU (100 нс) и суммарный I/O для оценки прогресса. */
    private long prevLogSize = -1;
    private long prevCpu = -1;
    private long prevIo = -1;
    /** Момент последнего замеченного прогресса. */
    private long lastProgressAt;
    /** О "нет прогресса" уже предупредили в журнале. */
    private boolean stallWarned;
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
        this.operationLimitMs = isLoadStage(stage) && subject != null
                ? subject.getEffectiveMaxLoadMinutes() * 60_000L
                : DEFAULT_KILL_AFTER_MS;
        this.processHelper = new ServerProcessHelper(processHost.getIp(), processHost.getSmbUser(),
                processHost.getSmbPassword(), 20);
    }

    /** Включено ли наблюдение для этой ПБ. */
    public static boolean isMonitored(ServerInfo server) {
        return server != null && !server.isCentral();
    }

    /** Этапы загрузки: для них действует лимит из карточки ПБ. */
    private static boolean isLoadStage(String stage) {
        return stage != null && stage.toLowerCase(Locale.ROOT).startsWith("загрузка");
    }

    /**
     * Проверяет, не запущен ли уже конфигуратор этой базы приложением. Возвращает текст
     * причины, если запущен, иначе {@code null}. Побочных действий не
     * выполняет: ждать освобождения или отменять операцию решает вызывающий
     * код (конфигуратор может держать старый автообмен).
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
            ServerProcessHelper helper = new ServerProcessHelper(processHost.getIp(),
                    processHost.getSmbUser(),
                    processHost.getSmbPassword(), 20);
            for (ServerProcessHelper.ProcessEntry entry : helper.listProcesses(imageName)) {
                if (isOurs(entry.commandLine, basePath)) {
                    return "конфигуратор уже запущен (PID " + entry.pid + ")";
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

    /** Останавливает наблюдение без отметки о зависании (ручной «Стоп»). */
    public void abortForStop() {
        aborted = true;
        message = "Операция остановлена пользователем";
        finished = true;
        if (thread != null) {
            thread.interrupt();
        }
    }

    /**
     * Принудительно завершает конфигураторы указанной базы и ждёт, пока они исчезнут.
     * Не блокирует ПБ и не пишет problems.log — это ручная остановка.
     */
    public static boolean stopConfigurators(ServerInfo processHost, ServerInfo subject, long timeoutMs) {
        if (!isMonitored(subject) || processHost == null) {
            return true;
        }
        String image = imageName(processHost);
        String basePath = normalizePath(processHost.getDatabasePath());
        if (image == null || basePath.isEmpty()) {
            return true;
        }
        ServerProcessHelper helper = new ServerProcessHelper(processHost.getIp(),
                processHost.getSmbUser(),
                processHost.getSmbPassword(), 20);
        long deadline = System.currentTimeMillis() + timeoutMs;
        boolean logged = false;
        while (true) {
            try {
                List<ServerProcessHelper.ProcessEntry> processes = helper.listProcesses(image);
                boolean found = false;
                for (ServerProcessHelper.ProcessEntry entry : processes) {
                    if (!isOurs(entry.commandLine, basePath)) continue;
                    found = true;
                    if (!logged) {
                        logged = true;
                        AppLogger.info("Стоп ПБ: завершаю конфигуратор PID " + entry.pid
                                + " на " + processHost.getName() + ".");
                    }
                    try {
                        helper.terminateProcess(entry.pid);
                    } catch (Exception e) {
                        AppLogger.warn("Стоп ПБ: не удалось завершить PID " + entry.pid
                                + ": " + e.getMessage());
                    }
                }
                if (!found) {
                    return true;
                }
            } catch (Exception e) {
                AppLogger.warn("Стоп ПБ: не удалось получить список процессов 1С: "
                        + e.getMessage());
                return false;
            }
            if (System.currentTimeMillis() >= deadline) {
                AppLogger.error("Стоп ПБ: конфигуратор не завершился за "
                        + (timeoutMs / 1000) + " с.");
                return false;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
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
                long logBytes = logSize();
                if (pid <= 0) {
                    pid = resolvePid();
                    if (pid > 0) {
                        AppLogger.info("HangGuard: «" + subject.getName()
                                + "» — найден процесс 1С PID " + pid);
                        ProcessWatchLog.write("PID", subject, processHost, stage, pid,
                                elapsed, logBytes, null, "");
                    }
                }

                if (pid > 0) {
                    ServerProcessHelper.ProcessMetrics metrics = null;
                    try {
                        metrics = processHelper.getProcessMetrics(pid);
                    } catch (Exception e) {
                        AppLogger.warn("HangGuard: метрики PID " + pid + " не получены: "
                                + e.getMessage());
                    }
                    boolean usable = isUsable(metrics);
                    if (!usable) {
                        boolean alive = false;
                        try {
                            alive = processHelper.isProcessAliveById(pid);
                        } catch (Exception e) {
                            AppLogger.warn("HangGuard: проверка PID " + pid + " не удалась: "
                                    + e.getMessage());
                        }
                        if (!alive) {
                            ProcessWatchLog.write("GONE", subject, processHost, stage, pid,
                                    elapsed, logBytes, null, "");
                            finished = true;
                            return;
                        }
                    } else {
                        lastMetrics = metrics;
                    }

                    long stalled = trackProgress(logBytes, usable ? metrics : null);
                    StringBuilder note = new StringBuilder(usable ? "" : "метрики недоступны");
                    if (stalled >= STALL_WARN_MS) {
                        if (note.length() > 0) {
                            note.append(", ");
                        }
                        note.append("нет прогресса ").append(stalled / 1000).append(" с");
                    }
                    ProcessWatchLog.write("SAMPLE", subject, processHost, stage, pid,
                            elapsed, logBytes, usable ? metrics : null, note.toString());

                    if (stalled >= NO_PROGRESS_MS) {
                        kill("нет прогресса " + (stalled / 1000) + " с: лог "
                                + sizeText(logBytes) + ", CPU "
                                + cpuText(usable ? metrics : null));
                        return;
                    }
                    if (stalled >= STALL_WARN_MS && !stallWarned) {
                        stallWarned = true;
                        AppLogger.warn("HangGuard: «" + subject.getName()
                                + "» — нет прогресса " + (stalled / 1000) + " с: лог "
                                + sizeText(logBytes) + ", CPU "
                                + cpuText(usable ? metrics : null) + "; завершу через "
                                + ((NO_PROGRESS_MS - stalled) / 1000) + " с");
                        ProcessWatchLog.write("STALL", subject, processHost, stage, pid,
                                elapsed, logBytes, usable ? metrics : null,
                                "нет прогресса " + (stalled / 1000) + " с");
                    }
                    if (elapsed >= operationLimitMs) {
                        kill("операция «" + stage + "» идёт более "
                                + (operationLimitMs / 60000) + " минут");
                        return;
                    }
                } else {
                    ProcessWatchLog.write("WAIT_PID", subject, processHost, stage, -1,
                            elapsed, logBytes, null, "");
                    if (elapsed >= operationLimitMs) {
                        message = "процесс 1С не найден за " + (operationLimitMs / 60000) + " минут";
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

    /**
     * Отмечает прогресс операции по росту CPU, счётчиков ввода-вывода и лога
     * 1С, возвращает, сколько миллисекунд прошло с последнего прогресса.
     * Возвращает -1, если метрики недоступны: без CPU/I-O лог ненадёжен (при
     * загрузке 1С может держать его пустым до самого конца), поэтому в этом
     * случае работает только жёсткий лимит.
     */
    private long trackProgress(long logBytes, ServerProcessHelper.ProcessMetrics metrics) {
        long now = System.currentTimeMillis();
        if (metrics == null) {
            lastProgressAt = now;
            return -1;
        }
        long io = metrics.readBytes + metrics.writeBytes;
        boolean progressed = prevCpu < 0
                || metrics.cpu100ns != prevCpu
                || io != prevIo
                || (logBytes >= 0 && logBytes != prevLogSize);
        prevCpu = metrics.cpu100ns;
        prevIo = io;
        if (logBytes >= 0) {
            prevLogSize = logBytes;
        }
        if (progressed) {
            if (stallWarned) {
                AppLogger.info("HangGuard: «" + subject.getName() + "» — прогресс возобновился");
            }
            lastProgressAt = now;
            stallWarned = false;
        } else if (lastProgressAt == 0) {
            lastProgressAt = now;
        }
        return now - lastProgressAt;
    }

    /**
     * Метрики пригодны для оценки прогресса. Если помощник вернул все нули,
     * данные считаются недоступными: иначе сбой опроса не отличить от
     * действительно замороженного процесса.
     */
    private static boolean isUsable(ServerProcessHelper.ProcessMetrics metrics) {
        return metrics != null && (metrics.cpu100ns > 0 || metrics.readBytes > 0
                || metrics.writeBytes > 0 || metrics.workingSet > 0);
    }

    private static String sizeText(long logBytes) {
        return logBytes >= 0 ? logBytes + " байт" : "файла нет";
    }

    private static String cpuText(ServerProcessHelper.ProcessMetrics metrics) {
        return metrics == null ? "н/д"
                : String.format(Locale.ROOT, "%.1f с", metrics.cpu100ns / 10_000_000.0);
    }

    private void kill(String reason) {
        killed = true;
        aborted = true;
        message = reason;
        AppLogger.error("HangGuard: «" + subject.getName() + "» — " + reason
                + "; завершаю процесс 1С PID " + pid);
        boolean terminated = false;
        try {
            terminated = processHelper.terminateProcess(pid);
        } catch (Exception e) {
            AppLogger.error("HangGuard: не удалось завершить PID " + pid + ": " + e.getMessage());
        }
        AppLogger.error("HangGuard: завершение PID " + pid
                + (terminated ? " принято локальным WMI" : " не подтверждено локальным WMI"));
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
            List<ServerProcessHelper.ProcessEntry> processes = processHelper.listProcesses(imageName);
            int configurators = 0;
            int withoutCommandLine = 0;
            String sample = null;
            for (ServerProcessHelper.ProcessEntry entry : processes) {
                if (entry.commandLine == null || entry.commandLine.isBlank()) {
                    withoutCommandLine++;
                    continue;
                }
                if (!isConfigurator(entry.commandLine) || !isAppLaunch(entry.commandLine)) {
                    // Обычная сессия пользователя или конфигуратор, запущенный
                    // вручную: их нельзя ни блокировать, ни завершать.
                    continue;
                }
                configurators++;
                if (commandLineHasBasePath(entry.commandLine, basePath)) {
                    return entry.pid;
                }
                if (sample == null) {
                    sample = entry.commandLine;
                }
            }
            // Диагностика: почему не нашли.
            if (!noMatchLogged && processes.isEmpty() && !noProcessLogged) {
                noProcessLogged = true;
                AppLogger.warn("HangGuard: локальный WMI не вернул процессы " + imageName
                        + " на " + processHost.getName());
            } else if (!noMatchLogged && configurators > 0) {
                noMatchLogged = true;
                AppLogger.warn("HangGuard: конфигураторы " + imageName
                        + ", запущенные приложением, найдены ("
                        + configurators + "), но ни один не совпал с базой '" + basePath
                        + "'. Пример: " + shorten(sample));
            } else if (!noMatchLogged && withoutCommandLine > 0
                    && withoutCommandLine == processes.size()) {
                noMatchLogged = true;
                AppLogger.warn("HangGuard: локальный WMI не вернул командную строку процессов "
                        + imageName + " на " + processHost.getName() + " ("
                        + withoutCommandLine + " шт.) — процесс 1С не опознать");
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

    /**
     * Наш процесс: конфигуратор (параметр {@code config}) нужной базы. {@code unload_<суффикс>.bat}
     * запускает 1С как {@code "<1cv7s.exe>" config /d"<база>" ...}.
     */
    private static boolean isOurs(String commandLine, String basePath) {
        return isConfigurator(commandLine) && isAppLaunch(commandLine)
                && commandLineHasBasePath(commandLine, basePath);
    }

    /**
     * Конфигуратор запущен приложением по сформированному им BAT: в командной
     * строке есть {@code /@c:\ae\aeparams_<суффикс>.prm}. Ручной запуск 1С
     * таким признаком не обладает и не должен считаться нашим.
     */
    private static boolean isAppLaunch(String commandLine) {
        String norm = commandLine == null ? "" : commandLine.toLowerCase(Locale.ROOT);
        return norm.contains("/@c:\\ae\\aeparams_") && norm.contains(".prm");
    }

    /**
     * Ищет путь базы в командной строке как отдельный сегмент. Учитывает
     * синтаксис 1С 7.7 {@code /DD:\...} и не путает {@code ...\Base} с {@code ...\Base2}.
     */
    private static boolean commandLineHasBasePath(String commandLine, String normalizedBasePath) {
        if (normalizedBasePath == null || normalizedBasePath.isEmpty()) {
            return false;
        }
        String norm = commandLine == null ? "" : commandLine.trim()
                .toLowerCase(java.util.Locale.ROOT);
        // /D<путь> и /D"<путь>" — убираем сам ключ, оставляя путь отдельным сегментом.
        // Делаем это до замены прямых слэшей: иначе ключ превращается в \d.
        norm = norm.replaceAll("(?i)/d", " ");
        norm = norm.replace('/', '\\');
        int from = 0;
        while (true) {
            int index = norm.indexOf(normalizedBasePath, from);
            if (index < 0) return false;
            int before = index - 1;
            int after = index + normalizedBasePath.length();
            boolean startOk = before < 0
                    || !isPathWordChar(norm.charAt(before));
            boolean endOk = after >= norm.length()
                    || (!isPathWordChar(norm.charAt(after)) && norm.charAt(after) != '-');
            if (startOk && endOk) return true;
            from = index + 1;
        }
    }

    private static boolean isPathWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '-';
    }

    /**
     * Запущен ли 1С как конфигуратор. Обычные сессии пользователей запускаются
     * без параметра {@code config}, поэтому их нельзя ни блокировать, ни завершать.
     */
    private static boolean isConfigurator(String commandLine) {
        String norm = normalizePath(commandLine);
        return norm.contains(" config ") || norm.startsWith("config ") || norm.endsWith(" config");
    }

    private static String shorten(String sample) {
        if (sample == null || sample.isEmpty()) {
            return "(нет)";
        }
        return sample.length() > 300 ? sample.substring(0, 300) + "..." : sample;
    }
}
