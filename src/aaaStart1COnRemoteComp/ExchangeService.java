package aaaStart1COnRemoteComp;

import java.io.File;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Выполняет обмен данными между центральными и периферийными серверами 1С.
 */
public class ExchangeService {

    private static final int MAX_RETRIES = 3;
    /**
     * Повтор этапа, когда 1С сообщает «Объект заблокирован»: раз в минуту,
     * не больше 15 раз. Дальше — уведомление и блокировка автообмена ПБ.
     */
    private static final int LOCK_RETRY_LIMIT = 15;
    /**
     * Ожидание освобождения конфигуратора базы (его может держать старый
     * автообмен): раз в 20 секунд, не больше 50 раз.
     */
    private static final int BUSY_WAIT_LIMIT = 50;
    private static final long BUSY_RETRY_DELAY_MS = 20_000L;
    /** Пауза перед повтором этапа при блокировке объекта. */
    private static final long RETRY_DELAY_MS = 60_000L;
    private static final int COPY_POLL_SECONDS = 15;
    private static final int COPY_POLL_INTERVAL_MS = 1000;

    /** Блокировки: отдельно по ЦБ и по конкретной базе (компьютер + путь). */
    private static final ConcurrentHashMap<String, ReentrantLock> LOCKS = new ConcurrentHashMap<>();
    /** ПБ, для которых прямо сейчас идёт обмен (для колонки «Автообмен»). */
    private static final Set<String> ACTIVE_IDS = ConcurrentHashMap.newKeySet();

    private static final class ExchangeLocks implements AutoCloseable {
        private final List<ReentrantLock> acquired;

        ExchangeLocks(List<ReentrantLock> acquired) {
            this.acquired = acquired;
        }

        @Override
        public void close() {
            for (int i = acquired.size() - 1; i >= 0; i--) {
                acquired.get(i).unlock();
            }
        }
    }

    private static String centralLockKey(ServerInfo centralServer) {
        centralServer.ensureId();
        return "c:" + centralServer.getId();
    }

    private static String dbLockKey(ServerInfo server) {
        if (server == null) return null;
        String host = normalizeKey(server.getComputerName()) + "|" + normalizeKey(server.getIp());
        String path = normalizeKey(server.getDatabasePath());
        while (path.endsWith("\\")) {
            path = path.substring(0, path.length() - 1);
        }
        if (path.isEmpty()) path = normalizeKey(server.getId());
        if (host.isBlank() && path.isBlank()) return null;
        return "d:" + host + "|" + path;
    }

    private static String normalizeKey(String value) {
        if (value == null) return "";
        return value.trim().toLowerCase(Locale.ROOT).replace('/', '\\');
    }

    /** Контекст ручной остановки операции (по одной операции на ЦБ). */
    private static final class StopContext {
        final Set<String> targetIds;
        final Thread thread;
        final Set<String> stopped = ConcurrentHashMap.newKeySet();
        volatile String currentTargetId;
        volatile ServerInfo currentProcessHost;
        volatile HangGuard currentGuard;

        StopContext(Set<String> targetIds, Thread thread) {
            this.targetIds = targetIds;
            this.thread = thread;
        }
    }

    private static final Map<String, StopContext> STOP_CONTEXTS = new ConcurrentHashMap<>();
    private static final ThreadLocal<StopContext> CURRENT_STOP = new ThreadLocal<>();

    private static StopContext beginStop(ServerInfo centralServer, List<ServerInfo> targets) {
        Set<String> ids = ConcurrentHashMap.newKeySet();
        if (targets != null) {
            for (ServerInfo target : targets) {
                if (target == null || target.isCentral()) continue;
                target.ensureId();
                if (target.getId() != null) ids.add(target.getId());
            }
        }
        StopContext ctx = new StopContext(ids, Thread.currentThread());
        for (String id : ids) {
            STOP_CONTEXTS.put(id, ctx);
        }
        CURRENT_STOP.set(ctx);
        return ctx;
    }

    private static void endStop(StopContext ctx) {
        if (ctx == null) return;
        for (String id : ctx.targetIds) {
            STOP_CONTEXTS.remove(id, ctx);
        }
        if (CURRENT_STOP.get() == ctx) {
            CURRENT_STOP.remove();
        }
    }

    private static void setStopTarget(ServerInfo peripheral, ServerInfo processHost) {
        StopContext ctx = CURRENT_STOP.get();
        if (ctx == null) return;
        ctx.currentTargetId = peripheral == null ? null : peripheral.getId();
        ctx.currentProcessHost = processHost;
        ctx.currentGuard = null;
    }

    private static void setStopGuard(HangGuard guard) {
        StopContext ctx = CURRENT_STOP.get();
        if (ctx != null) ctx.currentGuard = guard;
    }

    private static boolean isStopRequested(ServerInfo peripheral) {
        StopContext ctx = CURRENT_STOP.get();
        return ctx != null && peripheral != null && peripheral.getId() != null
                && ctx.stopped.contains(peripheral.getId());
    }

    private static StopContext requestStop(ServerInfo peripheral) {
        if (peripheral == null) return null;
        peripheral.ensureId();
        StopContext ctx = STOP_CONTEXTS.get(peripheral.getId());
        if (ctx == null) return null;
        ctx.stopped.add(peripheral.getId());
        boolean current = peripheral.getId().equals(ctx.currentTargetId);
        boolean all = !ctx.targetIds.isEmpty() && ctx.stopped.containsAll(ctx.targetIds);
        if (ctx.targetIds.size() == 1 || current || all) {
            HangGuard guard = ctx.currentGuard;
            if (guard != null) guard.abortForStop();
        }
        if (ctx.targetIds.size() == 1 || all) {
            ctx.thread.interrupt();
        }
        return ctx;
    }

    /**
     * Ручной «Стоп» для ПБ: прекращает текущую операцию и отложенные действия,
     * очищает Temp и снимает блокировку. Конфигуратор 1С не завершается.
     * Строка последнего этапа сохраняется.
     */
    public static boolean stopPeripheral(ServerInfo centralServer, ServerInfo peripheralServer) {
        if (peripheralServer == null) return true;
        StopContext ctx = requestStop(peripheralServer);
        if (ctx != null) {
            boolean all = !ctx.targetIds.isEmpty() && ctx.stopped.containsAll(ctx.targetIds);
            if (ctx.targetIds.size() == 1 || all) {
                // Ждём только завершения потока приложения; 1С не трогаем.
                try {
                    ctx.thread.join(10_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        if (centralServer != null) {
            clearExchangeTemp(centralServer, peripheralServer);
        }
        BlockedServers.unblock(peripheralServer);
        ExchangeStateStore.interrupt(peripheralServer, "Остановлено пользователем");
        return true;
    }

    private static ExchangeLocks acquireLocks(ServerInfo centralServer, List<ServerInfo> peripherals) {
        if (centralServer == null) return null;
        TreeSet<String> keys = new TreeSet<>();
        keys.add(centralLockKey(centralServer));
        String centralDb = dbLockKey(centralServer);
        if (centralDb != null) keys.add(centralDb);
        if (peripherals != null) {
            for (ServerInfo peripheral : peripherals) {
                String key = dbLockKey(peripheral);
                if (key != null) keys.add(key);
            }
        }
        List<ReentrantLock> acquired = new ArrayList<>();
        for (String key : keys) {
            ReentrantLock lock = LOCKS.computeIfAbsent(key, k -> new ReentrantLock());
            if (!lock.tryLock()) {
                for (int i = acquired.size() - 1; i >= 0; i--) {
                    acquired.get(i).unlock();
                }
                return null;
            }
            acquired.add(lock);
        }
        return new ExchangeLocks(acquired);
    }

    private static ExchangeResult busyError(ServerInfo centralServer) {
        String name = centralServer == null ? "?" : centralServer.getName();
        String message = "Для ЦБ «" + name
                + "» уже выполняется обмен. Дождитесь его завершения или выберите ПБ другой ЦБ.";
        AppLogger.warn(message);
        return new ExchangeResult(false, message);
    }

    /** true — прямо сейчас выполняется обмен (ручной или авто). */
    public static boolean isBusy() {
        return !ACTIVE_IDS.isEmpty();
    }

    /** true — для этой ЦБ уже выполняется обмен. */
    public static boolean isCentralBusy(ServerInfo centralServer) {
        if (centralServer == null) return false;
        ReentrantLock lock = LOCKS.get(centralLockKey(centralServer));
        return lock != null && lock.isLocked();
    }

    /** true — у ЦБ заполнен корректный суффикс обмена (5–10 символов). */
    public static boolean hasValidExchangeSuffix(ServerInfo centralServer) {
        return centralServer != null && ServerInfo.isValidExchangeSuffix(centralServer.getExchangeSuffix());
    }

    private static ExchangeResult suffixError(ServerInfo centralServer) {
        String name = centralServer == null ? "?" : centralServer.getName();
        String message = "У центральной базы «" + name
                + "» не заполнен суффикс обмена (5–10 символов). Обмен остановлен.";
        AppLogger.error(message);
        return new ExchangeResult(false, message);
    }

    /** true — для этой ПБ прямо сейчас выполняется обмен. */
    public static boolean isExchangeActive(ServerInfo server) {
        return server != null && server.getId() != null && ACTIVE_IDS.contains(server.getId());
    }

    private static void markActive(ServerInfo server) {
        if (server == null || server.isCentral()) return;
        server.ensureId();
        if (server.getId() != null) ACTIVE_IDS.add(server.getId());
    }

    private static void markActive(List<ServerInfo> servers) {
        if (servers == null) return;
        for (ServerInfo server : servers) markActive(server);
    }

    private static void clearActive(ServerInfo server) {
        if (server == null || server.getId() == null) return;
        ACTIVE_IDS.remove(server.getId());
    }

    private static void clearActive(List<ServerInfo> servers) {
        if (servers == null) return;
        for (ServerInfo server : servers) clearActive(server);
    }

    /**
     * Результат операции обмена.
     */
    public static class ExchangeResult {
        private final boolean success;
        private final String message;

        public ExchangeResult(boolean success, String message) {
            this.success = success;
            this.message = message;
        }

        public boolean isSuccess() { return success; }
        public String getMessage() { return message; }
    }

    /** Что делать после успешной выгрузки. */
    private enum AfterUnload {
        /** Только выгрузить данные; файл остаётся в папке источника. */
        NOTHING,
        /** Скопировать файл выбранным ПБ без загрузки в 1С (старое меню ЦБ). */
        COPY_ONLY,
        /** Скопировать файл и загрузить его. */
        COPY_AND_LOAD
    }

    /**
     * Полный обмен одной периферийной базы: выгрузка ЦБ → загрузка ПБ →
     * выгрузка ПБ → загрузка ЦБ. Блокируются ЦБ и базы участников.
     */
    public static ExchangeResult fullExchange(ServerInfo peripheralServer, ServerInfo centralServer) {
        if (!hasValidExchangeSuffix(centralServer)) {
            return suffixError(centralServer);
        }
        ExchangeLocks locks = acquireLocks(centralServer, List.of(peripheralServer));
        if (locks == null) {
            return busyError(centralServer);
        }
        try {
            StopContext stopCtx = beginStop(centralServer, List.of(peripheralServer));
            try {
                markActive(peripheralServer);
                ExchangeResult step1 = unloadFromCentralLocked(centralServer, List.of(peripheralServer),
                        AfterUnload.COPY_AND_LOAD);
                if (!step1.isSuccess()) {
                    return step1;
                }
                if (isStopRequested(peripheralServer)) {
                    return new ExchangeResult(false, "Операция остановлена пользователем.");
                }
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    if (isStopRequested(peripheralServer)) {
                        return new ExchangeResult(false, "Операция остановлена пользователем.");
                    }
                    return new ExchangeResult(false, "Полный обмен прерван.");
                }
                if (isStopRequested(peripheralServer)) {
                    return new ExchangeResult(false, "Операция остановлена пользователем.");
                }
                return unloadFromPeripheryLocked(peripheralServer, centralServer,
                        AfterUnload.COPY_AND_LOAD);
            } finally {
                endStop(stopCtx);
            }
        } finally {
            clearActive(peripheralServer);
            locks.close();
        }
    }

    /**
     * Выполняет выгрузку из центральной базы и загрузку в периферийные.
     * Один обмен за раз: если уже идёт другой, возвращает ошибку.
     */
    public static ExchangeResult unloadFromCentral(ServerInfo centralServer, List<ServerInfo> targets) {
        if (!hasValidExchangeSuffix(centralServer)) {
            return suffixError(centralServer);
        }
        ExchangeLocks locks = acquireLocks(centralServer, targets);
        if (locks == null) {
            return busyError(centralServer);
        }
        try {
            StopContext stopCtx = beginStop(centralServer, targets);
            try {
                markActive(targets);
                return unloadFromCentralLocked(centralServer, targets, AfterUnload.COPY_AND_LOAD);
            } finally {
                endStop(stopCtx);
            }
        } finally {
            clearActive(targets);
            locks.close();
        }
    }

    /** Только выгрузка из центра и раскладка файлов по ПБ, без загрузки в ПБ. */
    public static ExchangeResult unloadFromCentralOnly(ServerInfo centralServer, List<ServerInfo> targets) {
        if (!hasValidExchangeSuffix(centralServer)) {
            return suffixError(centralServer);
        }
        ExchangeLocks locks = acquireLocks(centralServer, targets);
        if (locks == null) {
            return busyError(centralServer);
        }
        try {
            StopContext stopCtx = beginStop(centralServer, targets);
            try {
                markActive(targets);
                return unloadFromCentralLocked(centralServer, targets, AfterUnload.COPY_ONLY);
            } finally {
                endStop(stopCtx);
            }
        } finally {
            clearActive(targets);
            locks.close();
        }
    }

    /**
     * Выгружает данные из центра для одной выбранной ПБ. Файл остаётся в CP
     * центральной базы; в Temp и на периферию он не передаётся.
     */
    public static ExchangeResult unloadCenterDataForPeriphery(ServerInfo peripheralServer,
            ServerInfo centralServer) {
        if (!hasValidExchangeSuffix(centralServer)) {
            return suffixError(centralServer);
        }
        List<ServerInfo> targets = List.of(peripheralServer);
        ExchangeLocks locks = acquireLocks(centralServer, targets);
        if (locks == null) {
            return busyError(centralServer);
        }
        try {
            StopContext stopCtx = beginStop(centralServer, targets);
            try {
                markActive(peripheralServer);
                return unloadFromCentralLocked(centralServer, targets, AfterUnload.NOTHING);
            } finally {
                endStop(stopCtx);
            }
        } finally {
            clearActive(peripheralServer);
            locks.close();
        }
    }

    private static ExchangeResult unloadFromCentralLocked(ServerInfo centralServer, List<ServerInfo> targets,
            AfterUnload afterUnload) {
        setStopTarget(targets.size() == 1 ? targets.get(0) : null, centralServer);
        if (targets.size() == 1 && isStopRequested(targets.get(0))) {
            return new ExchangeResult(false, "Операция остановлена пользователем.");
        }
        String mainOpId = "UC-" + (System.currentTimeMillis() % 100000);
        AppLogger.pushOperationId(mainOpId);
        AppLogger.setContextDbSign(centralServer.getDbSign() != null ? centralServer.getDbSign().trim() : "");
        StageTimer st = new StageTimer(1, "выгрузка из центра " + centralServer.getName()); 
        boolean stageLogged = false;
        String targetLabel = targets.size() == 1 ? targets.get(0).getName() : targets.size() + " ПБ";

        try {
            for (ServerInfo target : targets) {
                ExchangeStateStore.begin(target, ExchangeStage.UNLOAD_FROM_CENTER, mainOpId);
            }

            // Проверки
            if (targets.isEmpty()) {
                return new ExchangeResult(false, "Не выбрано ни одной базы для выгрузки.");
            }
            if (isBlank(centralServer.getProgram1CPath()) || isBlank(centralServer.getDatabasePath())) {
                return new ExchangeResult(false, "У центрального сервера не заполнены пути к 1С или базе.");
            }
            if (isBlank(centralServer.getSmbUser()) || isBlank(centralServer.getSmbPassword())) {
                return new ExchangeResult(false, "У центрального сервера не заполнены логин/пароль SMB/PsExec.");
            }
            if (!checkServerAvailabilityThorough(centralServer, "выгрузка из центральной базы")) {
                return new ExchangeResult(false, "Выгрузка отменена: центральный компьютер недоступен по Ping.");
            }
            st.mark("ping центра");

            // Собираем DBSIGN
            StringBuilder writeTo = new StringBuilder();
            for (ServerInfo t : targets) {
                String sign = t.getDbSign();
                if (sign == null) continue;
                sign = sign.trim();
                if (sign.isEmpty()) continue;
                if (writeTo.length() > 0) writeTo.append(",");
                writeTo.append(sign);
            }
            if (writeTo.length() == 0) {
                return new ExchangeResult(false, "Ни у одной из выбранных баз не заполнен DBSIGN.");
            }
            String writeToString = writeTo.toString();

            String remoteShare = "smb://" + centralServer.getIp() + "/ae$/";
            String logShare = remoteShare + "Log/";

            SmbFileTransfer transfer = new SmbFileTransfer(centralServer.getIp(),
                    centralServer.getSmbUser(), centralServer.getSmbPassword());

            // ПРОВЕРКА НАЛИЧИЯ ШАРЫ
            if (!transfer.shareExists("ae$")) {
                AppLogger.error("На сервере " + centralServer.getIp()
                        + " шара 'ae$' не найдена или недоступна.");
                return new ExchangeResult(false, "Шара 'ae$' не найдена или недоступна на сервере "
                        + centralServer.getName() + ": нет доступа или шара отсутствует.");
            }

            transfer.mkdir(remoteShare, "Log");

            String batContent = createUnloadBatContent(centralServer, centralServer);

            // BAT загружаем один раз, PRM — перед каждой попыткой: имя лога
            // уникально, чтобы ошибка не затиралась следующей попыткой.
            String batName = batFileName(centralServer);
            String prmName = prmFileName(centralServer);
            transfer.uploadBytes(batContent.getBytes(Charset.forName("Cp1251")), remoteShare, batName);
            st.mark("bat");

            File localLog = null;
            String fromSign = centralServer.getDbSign() != null ? centralServer.getDbSign().trim() : "";
            String toSigns = writeToString;

            int lockRetries = 0;
            for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
                for (ServerInfo target : targets) ExchangeStateStore.updateAttempt(target, attempt, mainOpId);

                String logFileName = generateLogFileName(centralServer, fromSign, toSigns);
                String prmContent = createUnloadPrmContent(logFileName, writeToString);
                try {
                    transfer.uploadBytes(prmContent.getBytes(Charset.forName("Cp1251")),
                            remoteShare, prmName);
                } catch (Exception e) {
                    AppLogger.error("Не удалось загрузить " + prmName + " для попытки " + attempt
                            + ": " + e.getMessage());
                    return new ExchangeResult(false, "Не удалось подготовить параметры 1С: " + e.getMessage());
                }
                st.mark("prm");
                AppLogger.info("Попытка выгрузки " + attempt + " из " + MAX_RETRIES
                        + "; лог: " + logFileName);

                ServerInfo subject = monitoredSubject(targets);
                // Конфигуратор базы может держать старый автообмен: ждём, а не отменяем этап.
                String busy = waitWhileBusy(centralServer, subject, "выгрузка ЦБ");
                if (busy != null) {
                    AppLogger.error("Выгрузка из центра отменена: " + busy);
                    return new ExchangeResult(false, busy);
                }

                HangGuard guard = HangGuard.start(centralServer, subject, "выгрузка ЦБ",
                        transfer, logShare, logFileName);
                setStopGuard(guard);
                RemoteExecutor.ExecutionResult execResult;
                try {
                    execResult = RemoteExecutor.execute(centralServer, batRemotePath(centralServer));
                } catch (Exception e) {
                    if (guard != null) {
                        guard.stop();
                    }
                    throw e;
                }
                AppLogger.info("Результат запуска BAT: " + execResult.getShortString());
                markProcess(st, execResult);
                st.mark("ожидание лога");

                try {
                    boolean logStarted = LogMonitor.waitForLogCreation(transfer, logShare, logFileName, guard == null ? 15 : 45, guard);
                    if (!logStarted) {
                        if (guard != null && guard.isAborted()) {
                            return new ExchangeResult(false, guard.getMessage());
                        }
                        AppLogger.error("Лог-файл не появился (попытка " + attempt + ").");
                        if (attempt < MAX_RETRIES) {
                            Thread.sleep(10000);
                            continue;
                        }
                        return new ExchangeResult(false, "Лог 1С не появился после " + MAX_RETRIES + " попыток.");
                    }

                    AppLogger.info("Лог-файл создан. Ожидаем завершения обмена...");
                    LogMonitor.LogResult logResult = LogMonitor.waitAndDownload(
                            transfer, logShare, logFileName, targets.size(), guard);
                    if (guard != null && guard.isAborted()) {
                        return new ExchangeResult(false, guard.getMessage());
                    }
                    if (logResult.isSuccess()) {
                        localLog = logResult.getLocalFile();
                        st.mark("лог скачан");
                        break;
                    }

                    AppLogger.error("Выгрузка: попытка " + attempt + " из " + MAX_RETRIES
                            + " завершилась ошибкой 1С: " + logResult.getErrorMessage());
                    if (isLockedError(logResult.getErrorMessage())) {
                        lockRetries++;
                        if (lockRetries > LOCK_RETRY_LIMIT) {
                            return lockRetryFailed(null, "выгрузка ЦБ", logResult.getErrorMessage());
                        }
                        AppLogger.warn("Объект заблокирован. Повтор этапа «выгрузка ЦБ» через "
                                + (RETRY_DELAY_MS / 1000) + " с (" + lockRetries + " из "
                                + LOCK_RETRY_LIMIT + ").");
                        if (!sleep(RETRY_DELAY_MS)) {
                            return new ExchangeResult(false, "Выгрузка прервана.");
                        }
                        attempt--; // повтор после блокировки не расходует обычные попытки
                        continue;
                    }
                    if (logResult.shouldStopRetrying()) {
                        return new ExchangeResult(false, logResult.getErrorMessage());
                    }
                    if (attempt < MAX_RETRIES) {
                        AppLogger.info("Повторяем запуск с новым " + prmName + " через 10 секунд.");
                        Thread.sleep(10000);
                    } else {
                        return new ExchangeResult(false, "Выгрузка не удалась после " + MAX_RETRIES
                                + " попыток. Последняя причина: " + logResult.getErrorMessage());
                    }
                } finally {
                    if (guard != null) {
                        guard.stop();
                    }
                }
            }

            if (localLog == null) {
                return new ExchangeResult(false, "Выгрузка не завершилась успешно.");
            }

            for (ServerInfo target : targets) {
                ExchangeStateStore.finish(target, ExchangeStatus.SUCCESS, "Выгрузка из центральной базы завершена", 0, mainOpId);
            }

            long stage1Size = exchangeFilesSize(centralServer, targets, "0.zip");
            if (afterUnload == AfterUnload.NOTHING) {
                AppLogger.result(st.resultText("Выгрузка из центра для " + targetLabel,
                        true, stage1Size));
                stageLogged = true;
                return new ExchangeResult(true, "Выгрузка из центра завершена");
            }
            boolean loadToPeripherals = afterUnload == AfterUnload.COPY_AND_LOAD;
            boolean allSuccess;
            if (loadToPeripherals) {
                // Полный обмен: этап 1 — только выгрузка; загрузка в ПБ будет этапом 2.
                AppLogger.result(st.resultText("Выгрузка из центра для " + targetLabel, true, stage1Size));
                stageLogged = true;
                allSuccess = copyAndLoadToPeripherals(centralServer, targets, mainOpId, true);
            } else {
                // Только выгрузка: результат — после раскладки файлов (или в Temp).
                allSuccess = copyAndLoadToPeripherals(centralServer, targets, mainOpId, false);
                AppLogger.result(st.resultText("Выгрузка из центра для " + targetLabel,
                        allSuccess, stage1Size));
                stageLogged = true;
            }
            if (allSuccess) {
                return new ExchangeResult(true, loadToPeripherals
                        ? "УСПЕШНОЕ ЗАВЕРШЕНИЕ ПРОЦЕССА ВЫГРУЗКИ ИЗ ЦЕНТРА И ЗАГРУЗКИ В ПЕРИФЕРИЮ"
                        : "ВЫГРУЗКА ИЗ ЦЕНТРА ЗАВЕРШЕНА");
            } else {
                return new ExchangeResult(false, "ПРОЦЕСС ЗАВЕРШЕН С ОШИБКАМИ (не все базы удалось загрузить)");
            }

        } catch (Exception e) {
            AppLogger.error("КРИТИЧЕСКАЯ ОШИБКА В ПРОЦЕССЕ ВЫГРУЗКИ: " + e.getMessage());
            return new ExchangeResult(false, "Критическая ошибка: " + e.getMessage());
        } finally {
            if (!stageLogged) {
                AppLogger.result(st.resultText("Выгрузка из центра для " + targetLabel, false));
            }
            for (ServerInfo target : targets) {
                ExchangeStateStore.failIfRunning(target, "Выгрузка из центральной базы не завершена; подробности в журнале приложения", mainOpId);
            }
            AppLogger.popOperationId();
            AppLogger.clearContextDbSign();
        }
    }

    /**
     * Выполняет выгрузку из периферийной базы и загрузку в центральную.
     * Один обмен за раз: если уже идёт другой, возвращает ошибку.
     */
    public static ExchangeResult unloadFromPeriphery(ServerInfo peripheralServer, ServerInfo centralServer) {
        if (!hasValidExchangeSuffix(centralServer)) {
            return suffixError(centralServer);
        }
        ExchangeLocks locks = acquireLocks(centralServer, List.of(peripheralServer));
        if (locks == null) {
            return busyError(centralServer);
        }
        try {
            StopContext stopCtx = beginStop(centralServer, List.of(peripheralServer));
            try {
                markActive(peripheralServer);
                return unloadFromPeripheryLocked(peripheralServer, centralServer,
                        AfterUnload.COPY_AND_LOAD);
            } finally {
                endStop(stopCtx);
            }
        } finally {
            clearActive(peripheralServer);
            locks.close();
        }
    }

    /**
     * Только выгрузка из ПБ: файл остаётся в PC периферийной базы.
     * В Temp и в ЦБ он не передаётся, загрузка в ЦБ не выполняется.
     */
    public static ExchangeResult unloadFromPeripheryOnly(ServerInfo peripheralServer, ServerInfo centralServer) {
        if (!hasValidExchangeSuffix(centralServer)) {
            return suffixError(centralServer);
        }
        ExchangeLocks locks = acquireLocks(centralServer, List.of(peripheralServer));
        if (locks == null) {
            return busyError(centralServer);
        }
        try {
            StopContext stopCtx = beginStop(centralServer, List.of(peripheralServer));
            try {
                markActive(peripheralServer);
                return unloadFromPeripheryLocked(peripheralServer, centralServer,
                        AfterUnload.NOTHING);
            } finally {
                endStop(stopCtx);
            }
        } finally {
            clearActive(peripheralServer);
            locks.close();
        }
    }

    /** Загружает в ЦБ ранее отправленный файл ПБ из PC центральной базы. */
    public static ExchangeResult loadToCenterOnly(ServerInfo centralServer, ServerInfo peripheralServer) {
        if (!hasValidExchangeSuffix(centralServer)) {
            return suffixError(centralServer);
        }
        ExchangeLocks locks = acquireLocks(centralServer, List.of(peripheralServer));
        if (locks == null) {
            return busyError(centralServer);
        }
        try {
            StopContext stopCtx = beginStop(centralServer, List.of(peripheralServer));
            try {
                markActive(peripheralServer);
                return loadCenterFromReadyFile(centralServer, peripheralServer);
            } finally {
                endStop(stopCtx);
            }
        } finally {
            clearActive(peripheralServer);
            locks.close();
        }
    }

    /** Загружает в ЦБ файл из PC; резервный поиск в Temp не выполняется. */
    private static ExchangeResult loadCenterFromReadyFile(ServerInfo centralServer,
            ServerInfo peripheralServer) {
        StageTimer.resetRegistry();
        String fileName = peripheralServer.getDbSign().trim() + "1.zip";
        String opId = "LC-" + (System.currentTimeMillis() % 100000);
        ExchangeResult result = runLoadStage(peripheralServer, ExchangeStage.LOAD_TO_CENTER,
                opId, () -> {
                    long size = ensureFileInFolder(centralServer, peripheralServer,
                            centralServer, "PC", fileName, false);
                    if (size <= 0) {
                        return new ExchangeResult(false, "Файл " + fileName
                                + " не найден в PC центральной базы. Сначала выполните отправку файла.");
                    }
                    return loadToCenter(centralServer, peripheralServer, opId, size);
                });
        StageTimer.reportAll("Загрузка в центр из " + peripheralServer.getName(), result.isSuccess());
        return result;
    }

    /** Загружает в ПБ ранее отправленный файл ЦБ из CP периферийной базы. */
    public static ExchangeResult loadToPeripheryOnly(ServerInfo peripheralServer, ServerInfo centralServer) {
        if (!hasValidExchangeSuffix(centralServer)) {
            return suffixError(centralServer);
        }
        ExchangeLocks locks = acquireLocks(centralServer, List.of(peripheralServer));
        if (locks == null) {
            return busyError(centralServer);
        }
        try {
            StopContext stopCtx = beginStop(centralServer, List.of(peripheralServer));
            try {
                markActive(peripheralServer);
                return loadPeripheryFromReadyFile(peripheralServer, centralServer);
            } finally {
                endStop(stopCtx);
            }
        } finally {
            clearActive(peripheralServer);
            locks.close();
        }
    }

    /** Загружает в ПБ файл из CP; резервный поиск в Temp не выполняется. */
    private static ExchangeResult loadPeripheryFromReadyFile(ServerInfo peripheralServer,
            ServerInfo centralServer) {
        StageTimer.resetRegistry();
        String fileName = peripheralServer.getDbSign().trim() + "0.zip";
        String opId = "LP-" + (System.currentTimeMillis() % 100000);
        ExchangeResult result = runLoadStage(peripheralServer, ExchangeStage.LOAD_TO_PERIPHERY,
                opId, () -> {
                    long size = ensureFileInFolder(centralServer, peripheralServer,
                            peripheralServer, "CP", fileName, false);
                    if (size <= 0) {
                        return new ExchangeResult(false, "Файл " + fileName
                                + " не найден в CP периферийной базы. Сначала выполните отправку файла.");
                    }
                    return loadToPeriphery(peripheralServer, centralServer, opId, size);
                });
        StageTimer.reportAll("Загрузка в " + peripheralServer.getName(), result.isSuccess());
        return result;
    }

    /** Загружает в выбранные ПБ ранее выгруженные файлы ЦБ. */
    public static ExchangeResult loadToPeripherals(ServerInfo centralServer, List<ServerInfo> targets) {
        if (!hasValidExchangeSuffix(centralServer)) {
            return suffixError(centralServer);
        }
        ExchangeLocks locks = acquireLocks(centralServer, targets);
        if (locks == null) {
            return busyError(centralServer);
        }
        try {
            StopContext stopCtx = beginStop(centralServer, targets);
            try {
                markActive(targets);
                StageTimer.resetRegistry();
                boolean allSuccess = true;
            for (ServerInfo target : targets) {
                if (isStopRequested(target)) {
                    ExchangeStateStore.interrupt(target, "Остановлено пользователем");
                    continue;
                }
                setStopTarget(target, target);
                String fileName = target.getDbSign().trim() + "0.zip";
                String opId = "LP-" + (System.currentTimeMillis() % 100000);
                ExchangeResult result = runLoadStage(target, ExchangeStage.LOAD_TO_PERIPHERY, opId, () -> {
                    long size = ensureFileInFolder(centralServer, target, target, "CP", fileName, true);
                    if (size <= 0) {
                        AppLogger.error("Загрузка в " + target.getName() + ": файл " + fileName
                                + " не найден ни в CP, ни в Temp.");
                        return new ExchangeResult(false, "Файл " + fileName
                                + " не найден ни в CP, ни в Temp.");
                    }
                    return loadToPeriphery(target, centralServer, opId, size);
                });
                if (!result.isSuccess()) allSuccess = false;
            }
                StageTimer.reportAll("Загрузка в периферию", allSuccess);
                return new ExchangeResult(allSuccess, allSuccess
                        ? "Загрузка в периферию завершена"
                        : "Не все ПБ удалось загрузить");
            } finally {
                endStop(stopCtx);
            }
        } finally {
            clearActive(targets);
            locks.close();
        }
    }

    /**
     * Копирует готовый файл ЦБ в CP выбранной ПБ через локальный Temp.
     * 1С не запускается; после проверки файла на ПБ копия в Temp удаляется.
     */
    public static ExchangeResult sendCenterFileToPeriphery(ServerInfo peripheralServer,
            ServerInfo centralServer) {
        return sendFileWithLocks(peripheralServer, centralServer, true);
    }

    /**
     * Копирует готовый файл ПБ в PC выбранной ЦБ через локальный Temp.
     * 1С не запускается; после проверки файла в ЦБ копия в Temp удаляется.
     */
    public static ExchangeResult sendPeripheryFileToCenter(ServerInfo peripheralServer,
            ServerInfo centralServer) {
        return sendFileWithLocks(peripheralServer, centralServer, false);
    }

    private static ExchangeResult sendFileWithLocks(ServerInfo peripheralServer,
            ServerInfo centralServer, boolean toPeriphery) {
        if (!hasValidExchangeSuffix(centralServer)) {
            return suffixError(centralServer);
        }
        ExchangeLocks locks = acquireLocks(centralServer, List.of(peripheralServer));
        if (locks == null) {
            return busyError(centralServer);
        }
        try {
            StopContext stopCtx = beginStop(centralServer, List.of(peripheralServer));
            try {
                markActive(peripheralServer);
                return sendFile(peripheralServer, centralServer, toPeriphery);
            } finally {
                endStop(stopCtx);
            }
        } finally {
            clearActive(peripheralServer);
            locks.close();
        }
    }

    private static ExchangeResult sendFile(ServerInfo peripheralServer, ServerInfo centralServer,
            boolean toPeriphery) {
        String sign = peripheralServer.getDbSign() == null
                ? "" : peripheralServer.getDbSign().trim();
        if (sign.isEmpty()) {
            return new ExchangeResult(false, "У периферийной базы не заполнен DBSIGN.");
        }
        String fileName = sign + (toPeriphery ? "0.zip" : "1.zip");
        String folderName = toPeriphery ? "CP" : "PC";
        ServerInfo source = toPeriphery ? centralServer : peripheralServer;
        ServerInfo target = toPeriphery ? peripheralServer : centralServer;
        ExchangeStage stage = toPeriphery
                ? ExchangeStage.SEND_TO_PERIPHERY : ExchangeStage.SEND_TO_CENTER;
        String opId = (toPeriphery ? "SP-" : "SC-")
                + (System.currentTimeMillis() % 100000);
        String resultLabel = toPeriphery
                ? "Отправка файла " + fileName + " на периферию " + peripheralServer.getName()
                : "Отправка файла " + fileName + " в Центр";
        long startedAt = System.currentTimeMillis();
        String previousContext = AppLogger.getContextDbSign();
        AppLogger.pushOperationId(opId);
        AppLogger.setContextDbSign(target.getDbSign() == null ? "" : target.getDbSign().trim());
        ExchangeStateStore.begin(peripheralServer, stage, opId);
        try {
            if (isStopRequested(peripheralServer)) {
                return recordSendFailure(peripheralServer, opId, resultLabel,
                        "Операция остановлена пользователем.", startedAt);
            }
            if (!checkServerAvailabilityFast(peripheralServer,
                    (toPeriphery ? "приём файла " : "отправка файла ") + fileName)) {
                return recordSendFailure(peripheralServer, opId, resultLabel,
                        "Периферийный компьютер недоступен по Ping. Отправка отменена.",
                        startedAt);
            }
            if (!checkServerAvailabilityFast(centralServer,
                    (toPeriphery ? "отправка файла " : "приём файла ") + fileName)) {
                return recordSendFailure(peripheralServer, opId, resultLabel,
                        "Центральный компьютер недоступен по Ping. Отправка отменена.",
                        startedAt);
            }

            File tempDir = exchangeTempDir(centralServer, peripheralServer);
            String fallbackMessage = "Каталог " + folderName + " получателя недоступен. Файл "
                    + fileName + " сохранён в Temp " + tempDir.getAbsolutePath()
                    + " для повтора отправки.";
            CopyResult copy = copyExchangeFileWithFallback(source, target, fileName,
                    folderName, fallbackMessage);
            if (copy.bytes > 0 && copy.onTarget) {
                long seconds = (System.currentTimeMillis() - startedAt) / 1000;
                AppLogger.result(resultLabel + " — успешно, " + (copy.bytes / 1024)
                        + " КБ, " + seconds + " с");
                ExchangeStateStore.finish(peripheralServer, ExchangeStatus.SUCCESS,
                        "Файл " + fileName + " доставлен в "
                                + (toPeriphery ? "CP периферийной базы" : "PC центральной базы"),
                        0, opId);
                return new ExchangeResult(true, "Файл " + fileName + " отправлен");
            }
            if (copy.bytes > 0) {
                return recordSendFailure(peripheralServer, opId, resultLabel,
                        "Файл " + fileName + " сохранён в Temp "
                                + tempDir.getAbsolutePath()
                                + ", но не доставлен получателю. Подробности в журнале.",
                        startedAt);
            }
            return recordSendFailure(peripheralServer, opId, resultLabel,
                    "Не удалось отправить файл " + fileName
                            + ". Подробности в журнале.", startedAt);
        } catch (Exception e) {
            AppLogger.error("Ошибка отправки файла " + fileName + ": " + e.getMessage());
            return recordSendFailure(peripheralServer, opId, resultLabel,
                    "Ошибка отправки файла " + fileName + ": " + e.getMessage(), startedAt);
        } finally {
            ExchangeStateStore.failIfRunning(peripheralServer,
                    stage.getTitle() + " не завершена; подробности в журнале приложения", opId);
            AppLogger.setContextDbSign(previousContext);
            AppLogger.popOperationId();
        }
    }

    private static ExchangeResult recordSendFailure(ServerInfo peripheralServer, String opId,
            String resultLabel, String message, long startedAt) {
        long seconds = (System.currentTimeMillis() - startedAt) / 1000;
        AppLogger.result(resultLabel + " — ошибка, " + seconds + " с");
        ExchangeStateStore.finish(peripheralServer, ExchangeStatus.FAILED, message, 0, opId);
        return new ExchangeResult(false, message);
    }

    /**
     * Полный обмен одной ПБ по направлению ЦБ → ПБ: выгрузка из ЦБ, отправка
     * файла через Temp и загрузка в ПБ. При ошибке следующие шаги не запускаются.
     */
    public static ExchangeResult exchangeCenterToPeriphery(ServerInfo peripheralServer,
            ServerInfo centralServer) {
        if (!hasValidExchangeSuffix(centralServer)) {
            return suffixError(centralServer);
        }
        List<ServerInfo> targets = List.of(peripheralServer);
        ExchangeLocks locks = acquireLocks(centralServer, targets);
        if (locks == null) {
            return busyError(centralServer);
        }
        try {
            StopContext stopCtx = beginStop(centralServer, targets);
            try {
                markActive(peripheralServer);
                ExchangeResult result = unloadFromCentralLocked(centralServer, targets,
                        AfterUnload.NOTHING);
                if (!result.isSuccess()) return result;
                result = sendFile(peripheralServer, centralServer, true);
                if (!result.isSuccess()) return result;
                return loadPeripheryFromReadyFile(peripheralServer, centralServer);
            } finally {
                endStop(stopCtx);
            }
        } finally {
            clearActive(peripheralServer);
            locks.close();
        }
    }

    /**
     * Полный обмен одной ПБ по направлению ПБ → ЦБ: выгрузка из ПБ, отправка
     * файла через Temp и загрузка в ЦБ. При ошибке следующие шаги не запускаются.
     */
    public static ExchangeResult exchangePeripheryToCenter(ServerInfo peripheralServer,
            ServerInfo centralServer) {
        if (!hasValidExchangeSuffix(centralServer)) {
            return suffixError(centralServer);
        }
        List<ServerInfo> targets = List.of(peripheralServer);
        ExchangeLocks locks = acquireLocks(centralServer, targets);
        if (locks == null) {
            return busyError(centralServer);
        }
        try {
            StopContext stopCtx = beginStop(centralServer, targets);
            try {
                markActive(peripheralServer);
                ExchangeResult result = unloadFromPeripheryLocked(peripheralServer,
                        centralServer, AfterUnload.NOTHING);
                if (!result.isSuccess()) return result;
                result = sendFile(peripheralServer, centralServer, false);
                if (!result.isSuccess()) return result;
                return loadCenterFromReadyFile(centralServer, peripheralServer);
            } finally {
                endStop(stopCtx);
            }
        } finally {
            clearActive(peripheralServer);
            locks.close();
        }
    }

    /**
     * Отражает отдельную ручную загрузку в колонке «Последний этап».
     * В полном обмене состояние этого этапа ведёт вызывающий код.
     */
    private static ExchangeResult runLoadStage(ServerInfo peripheralServer, ExchangeStage stage,
            String operationId, Supplier<ExchangeResult> action) {
        ExchangeStateStore.begin(peripheralServer, stage, operationId);
        try {
            ExchangeResult result = action.get();
            ExchangeStateStore.finish(peripheralServer,
                    result.isSuccess() ? ExchangeStatus.SUCCESS : ExchangeStatus.FAILED,
                    result.getMessage(), 0, operationId);
            return result;
        } finally {
            ExchangeStateStore.failIfRunning(peripheralServer,
                    stage.getTitle() + " не завершена; подробности в журнале приложения", operationId);
        }
    }

    /**
     * Проверяет файл в каталоге сервера. Если разрешён резервный Temp и файла
     * там нет, копирует его из локального Temp ПБ (старое меню ЦБ).
     */
    private static long ensureFileInFolder(ServerInfo centralServer, ServerInfo peripheralServer,
            ServerInfo host, String folder, String fileName, boolean allowTempFallback) {
        try {
            SmbFileTransfer transfer = new SmbFileTransfer(host.getIp(),
                    host.getSmbUser(), host.getSmbPassword());
            String path = buildServerSmbPath(host, folder);
            if (transfer.exists(path, fileName)) {
                return transfer.getSize(path, fileName);
            }
            if (!allowTempFallback) {
                AppLogger.error("Файл " + fileName + " не найден в " + path + ".");
                return 0;
            }
            File dir = exchangeTempDir(centralServer, peripheralServer);
            File local = new File(dir, fileName);
            if (!local.isFile()) {
                AppLogger.error("Файл " + fileName + " не найден ни в " + path + ", ни в "
                        + dir.getAbsolutePath());
                return 0;
            }
            AppLogger.warn("Файл " + fileName + " найден в " + dir.getAbsolutePath()
                    + "; копируем в " + path);
            transfer.upload(local.getAbsolutePath(), path, fileName);
            if (!transfer.exists(path, fileName)) {
                AppLogger.error("После копирования файл " + fileName + " не появился в " + path);
                return 0;
            }
            return transfer.getSize(path, fileName);
        } catch (Exception e) {
            AppLogger.error("Не удалось подготовить файл " + fileName + " в " + folder
                    + " на " + host.getName() + ": " + e.getMessage());
            return 0;
        }
    }

    private static ExchangeResult unloadFromPeripheryLocked(ServerInfo peripheralServer,
            ServerInfo centralServer, AfterUnload afterUnload) {
        setStopTarget(peripheralServer, peripheralServer);
        if (isStopRequested(peripheralServer)) {
            return new ExchangeResult(false, "Операция остановлена пользователем.");
        }
        String mainOpId = "UP-" + (System.currentTimeMillis() % 100000);
        AppLogger.pushOperationId(mainOpId);
        AppLogger.setContextDbSign(peripheralServer.getDbSign() != null ? peripheralServer.getDbSign().trim() : "");
        StageTimer st = new StageTimer(3, "выгрузка из периферии " + peripheralServer.getName());
        boolean stageLogged = false;
        String stageLabel = "Выгрузка из " + peripheralServer.getName();

        try {
            ExchangeStateStore.begin(peripheralServer, ExchangeStage.UNLOAD_FROM_PERIPHERY, mainOpId);

            if (isBlank(peripheralServer.getProgram1CPath()) || isBlank(peripheralServer.getDatabasePath())) {
                return new ExchangeResult(false, "У периферийного сервера не заполнены пути.");
            }
            if (isBlank(peripheralServer.getSmbUser()) || isBlank(peripheralServer.getSmbPassword())) {
                return new ExchangeResult(false, "У периферийного сервера не заполнены логин/пароль SMB.");
            }
            if (!checkServerAvailabilityThorough(peripheralServer, "выгрузка из периферийной базы")) {
                return new ExchangeResult(false, "Выгрузка отменена: периферийный компьютер недоступен по Ping.");
            }
            st.mark("ping периферии");
            if (!checkServerAvailabilityFast(centralServer, "передача выгруженных данных в центральную базу")) {
                return new ExchangeResult(false, "Операция отменена: центральный компьютер недоступен по Ping.");
            }
            st.mark("ping центра");

            String remoteShare = "smb://" + peripheralServer.getIp() + "/ae$/";
            String logShare = remoteShare + "Log/";

            SmbFileTransfer transfer = new SmbFileTransfer(peripheralServer.getIp(),
                    peripheralServer.getSmbUser(), peripheralServer.getSmbPassword());

            // ПРОВЕРКА НАЛИЧИЯ ШАРЫ
            if (!transfer.shareExists("ae$")) {
                AppLogger.error("На сервере " + peripheralServer.getIp()
                        + " шара 'ae$' не найдена или недоступна.");
                return new ExchangeResult(false, "Шара 'ae$' не найдена или недоступна на сервере "
                        + peripheralServer.getName() + ": нет доступа или шара отсутствует.");
            }

            transfer.mkdir(remoteShare, "Log");

            String batContent = createUnloadBatContent(peripheralServer, centralServer);
            String batName = batFileName(centralServer);
            String prmName = prmFileName(centralServer);
            transfer.uploadBytes(batContent.getBytes(Charset.forName("Cp866")), remoteShare, batName);
            st.mark("bat");

            LogMonitor.LogResult successfulLogResult = null;
            int lockRetries = 0;
            for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
                ExchangeStateStore.updateAttempt(peripheralServer, attempt, mainOpId);

                String logFileName = generateLogFileName(centralServer,
                        peripheralServer.getDbSign() != null ? peripheralServer.getDbSign().trim() : "",
                        centralServer.getDbSign() != null ? centralServer.getDbSign().trim() : ""
                );
                String prmContent = createUnloadPrmContent(logFileName, centralServer.getDbSign().trim());
                try {
                    transfer.uploadBytes(prmContent.getBytes(Charset.forName("Cp1251")),
                            remoteShare, prmName);
                } catch (Exception e) {
                    AppLogger.error("Не удалось загрузить " + prmName + " для попытки " + attempt
                            + ": " + e.getMessage());
                    return new ExchangeResult(false, "Не удалось подготовить параметры 1С: " + e.getMessage());
                }
                st.mark("prm");
                AppLogger.info("Попытка выгрузки " + attempt + " из " + MAX_RETRIES
                        + "; лог: " + logFileName);

                // Конфигуратор базы может держать старый автообмен: ждём, а не отменяем этап.
                String busy = waitWhileBusy(peripheralServer, peripheralServer, "выгрузка ПБ");
                if (busy != null) {
                    AppLogger.error("Выгрузка из периферии отменена: " + busy);
                    return new ExchangeResult(false, busy);
                }

                HangGuard guard = HangGuard.start(peripheralServer, peripheralServer, "выгрузка ПБ",
                        transfer, logShare, logFileName);
                setStopGuard(guard);
                RemoteExecutor.ExecutionResult execResult;
                try {
                    execResult = RemoteExecutor.execute(peripheralServer, batRemotePath(centralServer));
                } catch (Exception e) {
                    if (guard != null) {
                        guard.stop();
                    }
                    throw e;
                }
                AppLogger.info("Результат запуска BAT: " + execResult.getShortString());
                markProcess(st, execResult);
                st.mark("ожидание лога");

                try {
                    boolean logStarted = LogMonitor.waitForLogCreation(transfer, logShare, logFileName, guard == null ? 15 : 45, guard);
                    if (!logStarted) {
                        if (guard != null && guard.isAborted()) {
                            return new ExchangeResult(false, guard.getMessage());
                        }
                        AppLogger.error("Лог-файл не появился (попытка " + attempt + " из " + MAX_RETRIES + ").");
                        if (attempt < MAX_RETRIES) {
                            Thread.sleep(10000);
                            continue;
                        }
                        return new ExchangeResult(false, "Лог 1С не появился после " + MAX_RETRIES + " попыток.");
                    }

                    AppLogger.info("Лог-файл создан. Ожидаем завершения выгрузки...");
                    LogMonitor.LogResult logResult = LogMonitor.waitAndDownload(
                            transfer, logShare, logFileName, 1, guard);
                    if (guard != null && guard.isAborted()) {
                        return new ExchangeResult(false, guard.getMessage());
                    }
                    if (logResult.isSuccess()) {
                        successfulLogResult = logResult;
                        st.mark("лог скачан");
                        break;
                    }

                    AppLogger.error("Выгрузка на периферии: попытка " + attempt + " из " + MAX_RETRIES
                            + " завершилась ошибкой 1С: " + logResult.getErrorMessage());
                    if (isLockedError(logResult.getErrorMessage())) {
                        lockRetries++;
                        if (lockRetries > LOCK_RETRY_LIMIT) {
                            return lockRetryFailed(peripheralServer, "выгрузка ПБ", logResult.getErrorMessage());
                        }
                        AppLogger.warn("Объект заблокирован. Повтор этапа «выгрузка ПБ» через "
                                + (RETRY_DELAY_MS / 1000) + " с (" + lockRetries + " из "
                                + LOCK_RETRY_LIMIT + ").");
                        if (!sleep(RETRY_DELAY_MS)) {
                            return new ExchangeResult(false, "Выгрузка на периферии прервана.");
                        }
                        attempt--; // повтор после блокировки не расходует обычные попытки
                        continue;
                    }
                    if (logResult.shouldStopRetrying()) {
                        return new ExchangeResult(false, logResult.getErrorMessage());
                    }
                    if (attempt < MAX_RETRIES) {
                        AppLogger.info("Повторяем запуск с новым " + prmName + " через 10 секунд.");
                        Thread.sleep(10000);
                    } else {
                        return new ExchangeResult(false, "Выгрузка на периферии не удалась после " + MAX_RETRIES
                                + " попыток. Последняя причина: " + logResult.getErrorMessage());
                    }
                } finally {
                    if (guard != null) {
                        guard.stop();
                    }
                }
            }

            if (successfulLogResult == null) {
                return new ExchangeResult(false, "Выгрузка на периферии не завершилась успешно.");
            }

            String fileName = peripheralServer.getDbSign().trim() + "1.zip";
            if (afterUnload == AfterUnload.NOTHING) {
                long fileSize = exchangeFileSize(peripheralServer, "PC", fileName);
                ExchangeStateStore.finish(peripheralServer, ExchangeStatus.SUCCESS,
                        "Выгрузка из периферийной базы завершена, файл " + fileName
                                + " оставлен в PC", 0, mainOpId);
                AppLogger.result(st.resultText(stageLabel, true, fileSize));
                stageLogged = true;
                return new ExchangeResult(true, "Выгрузка из периферии завершена");
            }
            boolean loadToCenter = afterUnload == AfterUnload.COPY_AND_LOAD;

            // Перед копированием повторно проверяем оба компьютера:
            // за время выгрузки состояние сети могло измениться.
            if (!checkServerAvailabilityFast(peripheralServer, "чтение файла обмена с периферийного компьютера")
                    || !checkServerAvailabilityFast(centralServer, "копирование файла обмена на центральный компьютер")) {
                return new ExchangeResult(false, "Копирование отменено: один из компьютеров недоступен по Ping.");
            }
            st.mark("ping перед копированием");

            // Только если выгрузка прошла успешно, копируем файл
            String fallbackMessage = "Каталог PC центральной базы недоступен. Файл "
                    + fileName + " скопирован в папку "
                    + exchangeTempDir(centralServer, peripheralServer).getAbsolutePath();
            CopyResult copy = copyExchangeFileWithFallback(peripheralServer, centralServer,
                    fileName, "PC", fallbackMessage);
            long copiedBytes = copy.bytes;
            st.mark("файл скопирован");

            boolean allSuccess = (copiedBytes > 0);
            if (copiedBytes > 0) {
                long sizeInKb = copiedBytes / 1024;
                AppLogger.info("Скачан и отправлен файл обмена: " + fileName + " (Размер: " + sizeInKb + " КБ)");
                ExchangeStateStore.finish(peripheralServer, ExchangeStatus.SUCCESS,
                        "Выгрузка из периферийной базы завершена, файл передан в ЦБ", 0, mainOpId);

                if (loadToCenter) {
                    if (!copy.onTarget) {
                        AppLogger.error("Файл " + fileName + " остался в "
                                + exchangeTempDir(centralServer, peripheralServer).getAbsolutePath()
                                + "; загрузка в ЦБ невозможна.");
                        ExchangeStateStore.finish(peripheralServer, ExchangeStatus.FAILED,
                                "Файл обмена не попал в PC центральной базы", 0, mainOpId);
                        allSuccess = false;
                    } else {
                        AppLogger.result(st.resultText(stageLabel, true, copiedBytes));
                        stageLogged = true;

                        ExchangeStateStore.begin(peripheralServer, ExchangeStage.LOAD_TO_CENTER, mainOpId);
                        ExchangeResult loadResult = loadToCenter(centralServer, peripheralServer, mainOpId, copiedBytes);
                        ExchangeStateStore.finish(peripheralServer, loadResult.isSuccess() ? ExchangeStatus.SUCCESS : ExchangeStatus.FAILED,
                                loadResult.getMessage(), 0, mainOpId);
                        allSuccess = loadResult.isSuccess();
                    }
                } else {
                    // Только выгрузка: файл лёг в PC ЦБ или в Temp — операция выполнена.
                    AppLogger.result(st.resultText(stageLabel, true, copiedBytes));
                    stageLogged = true;
                    allSuccess = true;
                }
            } else {
                ExchangeStateStore.finish(peripheralServer, ExchangeStatus.FAILED,
                        "Не удалось скопировать файл обмена в центральную базу", 0, mainOpId);
                allSuccess = false;
            }

            if (allSuccess) {
                return new ExchangeResult(true, loadToCenter
                        ? "УСПЕШНОЕ ЗАВЕРШЕНИЕ ПРОЦЕССА ВЫГРУЗКИ ИЗ ПЕРИФЕРИИ И ЗАГРУЗКИ В ЦЕНТР"
                        : "ВЫГРУЗКА ИЗ ПЕРИФЕРИИ ЗАВЕРШЕНА");
            } else {
                return new ExchangeResult(false, "ПРОЦЕСС ЗАВЕРШЕН С ОШИБКАМИ (не удалось загрузить в центр)");
            }

        } catch (Exception e) {
            AppLogger.error("КРИТИЧЕСКАЯ ОШИБКА: " + e.getMessage());
            return new ExchangeResult(false, "Критическая ошибка: " + e.getMessage());
        } finally {
            if (!stageLogged) {
                AppLogger.result(st.resultText(stageLabel, false));
            }
            ExchangeStateStore.failIfRunning(peripheralServer, "Выгрузка из периферийной базы не завершена; подробности в журнале приложения", mainOpId);
            AppLogger.popOperationId();
            AppLogger.clearContextDbSign();
        }
    }

    // ============================================================
    //  ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ
    // ============================================================

    private static ExchangeResult loadToCenter(ServerInfo centralServer, ServerInfo peripheralServer,
            String operationId, long fileSizeBytes) {
        setStopTarget(peripheralServer, centralServer);
        if (isStopRequested(peripheralServer)) {
            return new ExchangeResult(false, "Операция остановлена пользователем.");
        }
        String subOpId = "DC-" + (System.currentTimeMillis() % 1000);
        AppLogger.pushOperationId(subOpId);

        // Меняем контекст на центральную базу (для лога)
        String previousContext = AppLogger.getContextDbSign();
        AppLogger.setContextDbSign(centralServer.getDbSign() != null ? centralServer.getDbSign().trim() : "");
        StageTimer st = new StageTimer(4, "загрузка в центр " + centralServer.getName());   
        boolean stageSuccess = false;
        String stageLabel = "Загрузка в центр из " + peripheralServer.getName();

        try {
            if (!checkServerAvailabilityThorough(centralServer, "загрузка в центральную базу")) {
                return new ExchangeResult(false, "Загрузка отменена: центральный компьютер недоступен по Ping.");
            }
            st.mark("ping");

            String remoteShare = "smb://" + centralServer.getIp() + "/ae$/";
            String logShare = remoteShare + "Log/";

            SmbFileTransfer transfer = new SmbFileTransfer(centralServer.getIp(),
                    centralServer.getSmbUser(), centralServer.getSmbPassword());
            transfer.mkdir(remoteShare, "Log");

            String batContent = createUnloadBatContent(centralServer, centralServer);

            String fromSign = peripheralServer.getDbSign() != null ? peripheralServer.getDbSign().trim() : "";
            String toSign = centralServer.getDbSign() != null ? centralServer.getDbSign().trim() : "";

            String batName = batFileName(centralServer);
            String prmName = prmFileName(centralServer);
            transfer.uploadBytes(batContent.getBytes(Charset.forName("Cp1251")), remoteShare, batName);
            st.mark("bat");

            int lockRetries = 0;
            for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
                ExchangeStateStore.updateAttempt(peripheralServer, attempt, operationId);

                String logFileName = generateLogFileName(centralServer, fromSign, toSign);
                String prmContent = createLoadPrmContent(logFileName, peripheralServer.getDbSign().trim());
                try {
                    transfer.uploadBytes(prmContent.getBytes(Charset.forName("Cp1251")),
                            remoteShare, prmName);
                } catch (Exception e) {
                    AppLogger.error("Не удалось загрузить " + prmName + " для попытки " + attempt
                            + ": " + e.getMessage());
                    return new ExchangeResult(false, "Не удалось подготовить параметры 1С: " + e.getMessage());
                }
                st.mark("prm");
                AppLogger.info("Попытка загрузки в центр " + attempt + " из " + MAX_RETRIES
                        + "; лог: " + logFileName);

                // Конфигуратор базы может держать старый автообмен: ждём, а не отменяем этап.
                String busy = waitWhileBusy(centralServer, peripheralServer, "загрузка ЦБ");
                if (busy != null) {
                    AppLogger.error("Загрузка в центр отменена: " + busy);
                    return new ExchangeResult(false, busy);
                }

                HangGuard guard = HangGuard.start(centralServer, peripheralServer, "загрузка ЦБ",
                        transfer, logShare, logFileName);
                setStopGuard(guard);
                RemoteExecutor.ExecutionResult execResult;
                try {
                    execResult = RemoteExecutor.execute(centralServer, batRemotePath(centralServer));
                } catch (Exception e) {
                    if (guard != null) {
                        guard.stop();
                    }
                    throw e;
                }
                AppLogger.info("Результат запуска BAT: " + execResult.getShortString());
                markProcess(st, execResult);
                st.mark("ожидание лога");

                try {
                    boolean logStarted = LogMonitor.waitForLogCreation(transfer, logShare, logFileName, 60, guard);
                    if (!logStarted) {
                        if (guard != null && guard.isAborted()) {
                            return new ExchangeResult(false, guard.getMessage());
                        }
                        AppLogger.error("Не удалось начать загрузку в центр (попытка " + attempt + ").");
                        if (attempt == MAX_RETRIES) {
                            return new ExchangeResult(false, "Не удалось начать загрузку в центр");
                        }
                        Thread.sleep(10000);
                        continue;
                    }

                    LogMonitor.LogResult logResult = LogMonitor.waitAndDownload(
                            transfer, logShare, logFileName, 1, guard);
                    if (guard != null && guard.isAborted()) {
                        return new ExchangeResult(false, guard.getMessage());
                    }
                    if (logResult.isSuccess()) {
                        st.mark("лог скачан");
                        stageSuccess = true;
                        deleteExchangeTempFile(centralServer, peripheralServer,
                                peripheralServer.getDbSign().trim() + "1.zip");
                        return new ExchangeResult(true, "Загрузка в центр завершена успешно");
                    } else {
                        AppLogger.warn("Попытка загрузки в центр " + attempt + " завершилась ошибкой.");
                        if (isLockedError(logResult.getErrorMessage())) {
                            lockRetries++;
                            if (lockRetries > LOCK_RETRY_LIMIT) {
                                return lockRetryFailed(peripheralServer, "загрузка ЦБ",
                                        logResult.getErrorMessage());
                            }
                            AppLogger.warn("Объект заблокирован. Повтор этапа «загрузка ЦБ» через "
                                    + (RETRY_DELAY_MS / 1000) + " с (" + lockRetries + " из "
                                    + LOCK_RETRY_LIMIT + ").");
                            if (!sleep(RETRY_DELAY_MS)) {
                                return new ExchangeResult(false, "Загрузка в центр прервана.");
                            }
                            attempt--; // повтор после блокировки не расходует обычные попытки
                            continue;
                        }
                        if (logResult.shouldStopRetrying()) {
                            return new ExchangeResult(false, logResult.getErrorMessage());
                        }
                        if (attempt < MAX_RETRIES) {
                            Thread.sleep(10000);
                        } else {
                            return new ExchangeResult(false, "Все " + MAX_RETRIES + " попытки загрузки в центр провалились");
                        }
                    }
                } finally {
                    if (guard != null) {
                        guard.stop();
                    }
                }
            }
            return new ExchangeResult(false, "Не удалось загрузить в центр");
        } catch (Exception e) {
            AppLogger.error("Ошибка при загрузке в центр: " + e.getMessage());
            return new ExchangeResult(false, "Ошибка: " + e.getMessage());
        } finally {
            AppLogger.result(st.resultText(stageLabel, stageSuccess, fileSizeBytes));
            AppLogger.popOperationId();
            AppLogger.setContextDbSign(previousContext);
        }
    }

    private static boolean copyAndLoadToPeripherals(ServerInfo centralServer, List<ServerInfo> targets,
            String operationId, boolean load) {
        AppLogger.info("Начинаем копирование" + (load ? " и загрузку" : "")
                + " на периферийные серверы...");
        try {
            Thread.sleep(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            for (ServerInfo peripheral : targets) {
                ExchangeStateStore.begin(peripheral, ExchangeStage.LOAD_TO_PERIPHERY, operationId);
                ExchangeStateStore.finish(peripheral, ExchangeStatus.FAILED, "Операция прервана до копирования файла", 0, operationId);
            }
            return false;
        }

        boolean allSuccess = true;
        int filesCopiedCount = 0;
        long totalCopiedBytes = 0;

        // Центральный сервер мог стать недоступен за время выгрузки.
        if (!checkServerAvailabilityFast(centralServer, "чтение файлов обмена с центрального компьютера")) {
            for (ServerInfo peripheral : targets) {
                ExchangeStateStore.begin(peripheral, ExchangeStage.LOAD_TO_PERIPHERY, operationId);
                ExchangeStateStore.finish(peripheral, ExchangeStatus.FAILED,
                        "Центральный компьютер недоступен при чтении файлов обмена", 0, operationId);
            }
            return false;
        }

        for (ServerInfo peripheral : targets) {
            if (isStopRequested(peripheral)) {
                ExchangeStateStore.interrupt(peripheral, "Остановлено пользователем");
                continue;
            }
            setStopTarget(peripheral, peripheral);
            if (load) {
                ExchangeStateStore.begin(peripheral, ExchangeStage.LOAD_TO_PERIPHERY, operationId);
            }
            if (isBlank(peripheral.getIp()) || isBlank(peripheral.getSmbUser())) {
                if (load) {
                    ExchangeStateStore.finish(peripheral, ExchangeStatus.FAILED, "Не заполнены данные для SMB", 0, operationId);
                }
                AppLogger.warn("Пропуск " + peripheral.getName() + ": не заполнены данные для SMB.");
                allSuccess = false;
                continue;
            }

            // Если конкретная периферия недоступна, пропускаем только её;
            // остальные выбранные базы продолжаем обрабатывать.
            if (!checkServerAvailabilityFast(peripheral, "копирование файла и загрузка в периферийную базу")) {
                if (load) {
                    ExchangeStateStore.finish(peripheral, ExchangeStatus.FAILED, "Периферийный компьютер недоступен по Ping", 0, operationId);
                }
                allSuccess = false;
                continue;
            }

            String zipFileName = peripheral.getDbSign().trim() + "0.zip";
            String centralShare = centralServer.getShareName();
            String centralCpPath = "smb://" + centralServer.getIp() + "/" + centralShare + "/CP/";

            SmbFileTransfer centralTransfer = new SmbFileTransfer(centralServer.getIp(),
                    centralServer.getSmbUser(), centralServer.getSmbPassword());

            boolean fileFound = false;
            for (int i = 0; i < COPY_POLL_SECONDS; i++) {
                try {
                    if (centralTransfer.exists(centralCpPath, zipFileName)) {
                        fileFound = true;
                        break;
                    }
                } catch (Exception e) {
                    // Игнорируем ошибки SMB при проверке, пробуем в следующий раз
                    AppLogger.warn("Ошибка проверки файла " + zipFileName + ": " + e.getMessage());
                }

                AppLogger.info("Ожидаем появления файла " + zipFileName + " на центральном сервере...");
                try {
                    Thread.sleep(COPY_POLL_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            if (!fileFound) {
                AppLogger.error("Файл " + zipFileName + " так и не появился на центральном сервере.");
                if (load) {
                    ExchangeStateStore.finish(peripheral, ExchangeStatus.FAILED, "Файл обмена не появился на центральном сервере", 0, operationId);
                }
                allSuccess = false;
                continue;
            }

            // Повторная проверка непосредственно перед передачей файла.
            if (!checkServerAvailabilityFast(centralServer, "чтение файла " + zipFileName)
                    || !checkServerAvailabilityFast(peripheral, "приём файла " + zipFileName)) {
                if (load) {
                    ExchangeStateStore.finish(peripheral, ExchangeStatus.FAILED, "Один из компьютеров недоступен по Ping при копировании файла", 0, operationId);
                }
                allSuccess = false;
                continue;
            }

            String fallbackMessage = "Каталог CP периферийной базы недоступен. Файл "
                    + zipFileName + " скопирован в папку "
                    + exchangeTempDir(centralServer, peripheral).getAbsolutePath();
            CopyResult copy = copyExchangeFileWithFallback(centralServer, peripheral,
                    zipFileName, "CP", fallbackMessage);
            if (copy.bytes > 0) {
                filesCopiedCount++;
                totalCopiedBytes += copy.bytes;
                if (load) {
                    if (!copy.onTarget) {
                        AppLogger.error("Файл " + zipFileName + " остался в "
                                + exchangeTempDir(centralServer, peripheral).getAbsolutePath()
                                + "; загрузка в ПБ невозможна.");
                        ExchangeStateStore.finish(peripheral, ExchangeStatus.FAILED,
                                "Файл обмена не попал в CP периферийной базы", 0, operationId);
                        allSuccess = false;
                        continue;
                    }
                    ExchangeResult loadResult = loadToPeriphery(peripheral, centralServer, operationId, copy.bytes);
                    ExchangeStateStore.finish(peripheral, loadResult.isSuccess() ? ExchangeStatus.SUCCESS : ExchangeStatus.FAILED,
                            loadResult.getMessage(), 0, operationId);
                    if (!loadResult.isSuccess()) allSuccess = false;
                }
            } else {
                if (load) {
                    ExchangeStateStore.finish(peripheral, ExchangeStatus.FAILED, "Не удалось скопировать файл обмена на периферию", 0, operationId);
                }
                allSuccess = false;
            }
        }

        if (filesCopiedCount > 0) {
            long sizeInKb = totalCopiedBytes / 1024;
            AppLogger.info("Скопировано файлов: " + filesCopiedCount
                    + ", суммарный объём: " + sizeInKb + " КБ");
        }

        return allSuccess;
    }

    private static ExchangeResult loadToPeriphery(ServerInfo peripheralServer, ServerInfo centralServer,
            String operationId, long fileSizeBytes) {
        setStopTarget(peripheralServer, peripheralServer);
        if (isStopRequested(peripheralServer)) {
            return new ExchangeResult(false, "Операция остановлена пользователем.");
        }
        String subOpId = "DP-" + (System.currentTimeMillis() % 1000);
        AppLogger.pushOperationId(subOpId);

        // Меняем контекст на периферийную базу
        String previousContext = AppLogger.getContextDbSign();
        AppLogger.setContextDbSign(peripheralServer.getDbSign() != null ? peripheralServer.getDbSign().trim() : "");
        StageTimer st = new StageTimer(2, "загрузка в периферию " + peripheralServer.getName()); 
        boolean stageSuccess = false;
        String stageLabel = "Загрузка в " + peripheralServer.getName();

        try {
            if (!checkServerAvailabilityThorough(peripheralServer, "загрузка в периферийную базу")) {
                return new ExchangeResult(false, "Загрузка отменена: периферийный компьютер недоступен по Ping.");
            }
            st.mark("ping");

            if (isBlank(peripheralServer.getProgram1CPath()) || isBlank(peripheralServer.getDatabasePath())) {
                return new ExchangeResult(false, "У периферийного сервера не заполнены пути к 1С или базе.");
            }
            if (isBlank(centralServer.getDbSign())) {
                return new ExchangeResult(false, "У центральной базы не заполнен DBSIGN.");
            }

            String remoteShare = "smb://" + peripheralServer.getIp() + "/ae$/";
            String logShare = remoteShare + "Log/";

            SmbFileTransfer transfer = new SmbFileTransfer(peripheralServer.getIp(),
                    peripheralServer.getSmbUser(), peripheralServer.getSmbPassword());
            transfer.mkdir(remoteShare, "Log");

            String batContent = createPeripheryLoadBatContent(peripheralServer, centralServer);
            String batName = batFileName(centralServer);
            String prmName = prmFileName(centralServer);

            String fromSign = centralServer.getDbSign() != null ? centralServer.getDbSign().trim() : "";
            String toSign = peripheralServer.getDbSign() != null ? peripheralServer.getDbSign().trim() : "";
            int lockRetries = 0;
            for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
                ExchangeStateStore.updateAttempt(peripheralServer, attempt, operationId);
                String logFileName = generateLogFileName(centralServer, fromSign, toSign);

                String prmContent = createPeripheryLoadPrmContent(logFileName, centralServer.getDbSign().trim());

                // Загружаем файлы разом
                transfer.uploadBytes(batContent.getBytes(Charset.forName("Cp1251")), remoteShare, batName);
                transfer.uploadBytes(prmContent.getBytes(Charset.forName("Cp1251")), remoteShare, prmName);
                st.mark("bat+prm");

                AppLogger.info("Загружены " + batName + " и " + prmName
                        + "; Попытка загрузки " + attempt + " из " + MAX_RETRIES);

                // Конфигуратор базы может держать старый автообмен: ждём, а не отменяем этап.
                String busy = waitWhileBusy(peripheralServer, peripheralServer, "загрузка ПБ");
                if (busy != null) {
                    AppLogger.error("Загрузка в периферию отменена: " + busy);
                    return new ExchangeResult(false, busy);
                }

                HangGuard guard = HangGuard.start(peripheralServer, peripheralServer, "загрузка ПБ",
                        transfer, logShare, logFileName);
                setStopGuard(guard);
                RemoteExecutor.ExecutionResult execResult;
                try {
                    execResult = RemoteExecutor.execute(peripheralServer, batRemotePath(centralServer));
                } catch (Exception e) {
                    if (guard != null) {
                        guard.stop();
                    }
                    throw e;
                }
                AppLogger.info("Результат запуска BAT: " + execResult.getShortString());
                markProcess(st, execResult);
                st.mark("ожидание лога");

                try {
                    boolean logStarted = LogMonitor.waitForLogCreation(transfer, logShare, logFileName, guard == null ? 10 : 45, guard);
                    if (!logStarted) {
                        if (guard != null && guard.isAborted()) {
                            return new ExchangeResult(false, guard.getMessage());
                        }
                        AppLogger.error("Не удалось начать загрузку (попытка " + attempt + ").");
                        if (attempt == MAX_RETRIES) {
                            return new ExchangeResult(false, "Не удалось начать загрузку на " + peripheralServer.getName());
                        }
                        Thread.sleep(10000);
                        continue;
                    }

                    AppLogger.info("Лог-файл создан. Ожидаем завершения загрузки...");
                    LogMonitor.LogResult logResult = LogMonitor.waitAndDownload(
                            transfer, logShare, logFileName, 1, guard);
                    if (guard != null && guard.isAborted()) {
                        return new ExchangeResult(false, guard.getMessage());
                    }

                    if (logResult.isSuccess()) {
                        st.mark("лог скачан");
                        stageSuccess = true;
                        deleteExchangeTempFile(centralServer, peripheralServer,
                                peripheralServer.getDbSign().trim() + "0.zip");
                        return new ExchangeResult(true, "Загрузка на периферию завершена успешно");
                    } else {
                        AppLogger.warn("Попытка загрузки " + attempt + " завершилась ошибкой.");
                        if (isLockedError(logResult.getErrorMessage())) {
                            lockRetries++;
                            if (lockRetries > LOCK_RETRY_LIMIT) {
                                return lockRetryFailed(peripheralServer, "загрузка ПБ",
                                        logResult.getErrorMessage());
                            }
                            AppLogger.warn("Объект заблокирован. Повтор этапа «загрузка ПБ» через "
                                    + (RETRY_DELAY_MS / 1000) + " с (" + lockRetries + " из "
                                    + LOCK_RETRY_LIMIT + ").");
                            if (!sleep(RETRY_DELAY_MS)) {
                                return new ExchangeResult(false, "Загрузка на периферию прервана.");
                            }
                            attempt--; // повтор после блокировки не расходует обычные попытки
                            continue;
                        }
                        if (logResult.shouldStopRetrying()) {
                            return new ExchangeResult(false, logResult.getErrorMessage());
                        }
                        if (attempt < MAX_RETRIES) {
                            AppLogger.info("Ждем 10 секунд перед повтором...");
                            Thread.sleep(10000);
                        } else {
                            return new ExchangeResult(false, "Все " + MAX_RETRIES + " попытки провалились");
                        }
                    }
                } finally {
                    if (guard != null) {
                        guard.stop();
                    }
                }
            }
            return new ExchangeResult(false, "Не удалось загрузить на периферию");
        } catch (Exception e) {
            AppLogger.error(">>> ОШИБКА ЗАГРУЗКИ НА " + peripheralServer.getName() + ": " + e.getMessage() + " <<<");
            return new ExchangeResult(false, "Ошибка: " + e.getMessage());
        } finally {
            AppLogger.result(st.resultText(stageLabel, stageSuccess, fileSizeBytes));
            AppLogger.popOperationId();
            AppLogger.setContextDbSign(previousContext);
        }
    }

    /** ПБ, для которой ведётся наблюдение за зависанием (SMP/XXX), либо первая из списка. */
    private static ServerInfo monitoredSubject(List<ServerInfo> targets) {
        if (targets == null || targets.isEmpty()) {
            return null;
        }
        for (ServerInfo target : targets) {
            if (HangGuard.isMonitored(target)) {
                return target;
            }
        }
        return targets.get(0);
    }

    /**
     * Проставляет метки запуска/возврата процесса и пишет его длительность.
     * Основное время работы 1С берётся из её лога.
     */
    private static void markProcess(StageTimer st, RemoteExecutor.ExecutionResult exec) {
        st.markAt("процесс запущен", exec.getStartedAt());
        st.markAt("процесс завершён", exec.getFinishedAt());
        if (exec.getFinishedAt() > exec.getStartedAt()) {
            AppLogger.info("Процесс работал " + (exec.getFinishedAt() - exec.getStartedAt())
                    + " мс, exit=" + exec.getExitCode());
        }
    }

    /**
     * Формирует SMB-путь к каталогу назначения.
     * При заполненном networkPath ожидается UNC-путь вида
     * \\server\share\path\to\database; имя хоста из UNC не используется,
     * подключение выполняется по IP из настроек сервера.
     */
    private static String safeTempPart(String value) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) return "unknown";
        return text.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** Локальный Temp конкретной ПБ: <base>/Temp/<суффикс ЦБ>/<dbSign ПБ>. */
    private static File exchangeTempDir(ServerInfo centralServer, ServerInfo peripheralServer) {
        String suffix = safeTempPart(centralServer == null ? null : centralServer.getExchangeSuffix());
        String sign = safeTempPart(peripheralServer == null ? null : peripheralServer.getDbSign());
        File dir = new File(new File(AppPaths.temp().toFile(), suffix), sign);
        if (!dir.exists() && !dir.mkdirs()) {
            AppLogger.error("Не удалось создать каталог Temp: " + dir.getAbsolutePath());
        }
        return dir;
    }

    private static void deleteExchangeTempFile(ServerInfo centralServer, ServerInfo peripheralServer,
            String fileName) {
        File dir = exchangeTempDir(centralServer, peripheralServer);
        File file = new File(dir, fileName);
        if (file.isFile() && !file.delete()) {
            AppLogger.warn("Не удалось удалить временный файл: " + file.getAbsolutePath());
        }
    }

    /** Удаляет всю папку Temp конкретной ПБ (кнопка «Очистить»). */
    public static void clearExchangeTemp(ServerInfo centralServer, ServerInfo peripheralServer) {
        File dir = exchangeTempDir(centralServer, peripheralServer);
        deleteRecursively(dir);
        AppLogger.info("Каталог Temp ПБ «" + (peripheralServer == null ? "?" : peripheralServer.getName())
                + "» очищен: " + dir.getAbsolutePath());
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        if (!file.delete()) {
            AppLogger.warn("Не удалось удалить: " + file.getAbsolutePath());
        }
    }

    private static String buildServerSmbPath(ServerInfo server, String folderName) {
        String networkPath = server.getNetworkPath();
        if (networkPath != null && !networkPath.isBlank()) {
            String normalized = networkPath.trim().replace('\\', '/');
            while (normalized.startsWith("/")) {
                normalized = normalized.substring(1);
            }
            while (normalized.endsWith("/")) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }

            String[] parts = normalized.split("/+");
            // В UNC первые два компонента — имя сервера и имя общей папки.
            // Используем их без подмены на IP: сетевой путь может содержать
            // DNS-имя (например, \\\\bjtrade.lan\\dfsroot\\1C\\Bases\\Dakort).
            if (parts.length < 2) {
                throw new IllegalArgumentException("Некорректный сетевой путь сервера "
                        + server.getName() + ": " + networkPath
                        + ". Ожидается UNC-путь с именем сервера и общей папки.");
            }

            StringBuilder smbPath = new StringBuilder("smb://")
                    .append(parts[0]).append('/').append(parts[1]).append('/');
            for (int i = 2; i < parts.length; i++) {
                smbPath.append(parts[i]).append('/');
            }
            smbPath.append(folderName).append('/');
            return smbPath.toString();
        }

        // Обратная совместимость для серверов, у которых сетевой путь не задан.
        String share = server.getShareName();
        if (share == null || share.isBlank()) {
            throw new IllegalArgumentException("Не задано имя SMB-ресурса или сетевой путь для сервера "
                    + server.getName());
        }
        return "smb://" + server.getIp() + "/" + share + "/" + folderName + "/";
    }

    /** Суммарный размер файлов обмена указанного вида на центральной базе. */
    private static long exchangeFilesSize(ServerInfo centralServer, List<ServerInfo> targets, String suffix) {
        if (centralServer == null || isBlank(centralServer.getShareName())) {
            return 0;
        }
        SmbFileTransfer transfer = new SmbFileTransfer(centralServer.getIp(),
                centralServer.getSmbUser(), centralServer.getSmbPassword());
        String path = "smb://" + centralServer.getIp() + "/" + centralServer.getShareName() + "/CP/";
        long total = 0;
        for (ServerInfo target : targets) {
            if (isBlank(target.getDbSign())) continue;
            try {
                total += Math.max(0, transfer.getSize(path, target.getDbSign().trim() + suffix));
            } catch (Exception e) {
                // Размер необязателен: результат этапа всё равно пишем.
            }
        }
        return total;
    }

    /** Размер уже выгруженного файла на сервере; 0, если файл или размер недоступны. */
    private static long exchangeFileSize(ServerInfo server, String folderName, String fileName) {
        if (server == null || isBlank(fileName)) return 0;
        try {
            SmbFileTransfer transfer = new SmbFileTransfer(server.getIp(),
                    server.getSmbUser(), server.getSmbPassword());
            String path = buildServerSmbPath(server, folderName);
            if (!transfer.exists(path, fileName)) {
                AppLogger.warn("Файл " + fileName + " не найден в " + path);
                return 0;
            }
            return Math.max(0, transfer.getSize(path, fileName));
        } catch (Exception e) {
            AppLogger.warn("Не удалось получить размер файла " + fileName
                    + " на " + server.getName() + ": " + e.getMessage());
            return 0;
        }
    }

    /** Результат копирования: размер и признак, что файл лёг именно на целевой сервер. */
    private static final class CopyResult {
        final long bytes;
        final boolean onTarget;

        CopyResult(long bytes, boolean onTarget) {
            this.bytes = bytes;
            this.onTarget = onTarget;
        }
    }

    /**
     * Копирует файл через локальный Temp. Если целевой каталог недоступен и задан
     * {@code fallbackMessage}, файл остаётся в {@link AppPaths#temp()} и пишется
     * предупреждение; результат помечается как {@code onTarget = false}.
     */
    private static CopyResult copyExchangeFileWithFallback(ServerInfo sourceServer, ServerInfo targetServer,
            String fileName, String folderName, String fallbackMessage) {
        // Для источника и назначения используем полный сетевой путь из настроек сервера.
        // Это важно, когда имя SMB-ресурса отличается от имени каталога базы.
        String sourcePath = null;
        String targetPath = null;

        ServerInfo central = sourceServer.isCentral() ? sourceServer : targetServer;
        ServerInfo peripheral = sourceServer.isCentral() ? targetServer : sourceServer;
        File tempDir = exchangeTempDir(central, peripheral);
        String localTempFilePath = tempDir.getAbsolutePath() + File.separator + fileName;
        File cachedTempFile = new File(localTempFilePath);
        boolean hadCachedTemp = cachedTempFile.isFile() && cachedTempFile.length() > 0;
        boolean downloadStarted = false;
        String stage = "подготовка путей";
        long sizeInBytes = 0;
        boolean keepTemp = false;

        try {
            sourcePath = buildServerSmbPath(sourceServer, folderName);
            targetPath = buildServerSmbPath(targetServer, folderName);
            AppLogger.info("Копирование " + fileName + ": источник на сервере "
                    + sourceServer.getName() + " — " + sourcePath + fileName);
            AppLogger.info("Копирование " + fileName + ": локальный временный файл — " + localTempFilePath);
            AppLogger.info("Копирование " + fileName + ": назначение на сервере "
                    + targetServer.getName() + " — " + targetPath + fileName);

            SmbFileTransfer sourceTransfer = new SmbFileTransfer(sourceServer.getIp(),
                    sourceServer.getSmbUser(), sourceServer.getSmbPassword());

            // Этап 1. Проверяем наличие исходного файла.
            stage = "проверка наличия файла на исходном сервере";
            AppLogger.info("Этап 1/5: проверяем наличие " + fileName + " на " + sourceServer.getName() + "...");
            if (!sourceTransfer.exists(sourcePath, fileName)) {
                AppLogger.error("Этап 1/5: файл " + fileName + " не найден: " + sourcePath);
                return new CopyResult(0, false);
            }
            long sourceSize = sourceTransfer.getSize(sourcePath, fileName);
            AppLogger.info("Этап 1/5: файл найден на исходном сервере. Размер: " + sourceSize + " байт.");

            // Этап 2. Скачиваем файл на компьютер с приложением.
            stage = "скачивание файла с исходного сервера на локальный компьютер";
            AppLogger.info("Этап 2/5: начинаем скачивание " + fileName + " на локальный компьютер...");
            downloadStarted = true;
            sourceTransfer.download(sourcePath, fileName, localTempFilePath);

            // Этап 3. Проверяем локальный файл и его размер.
            stage = "проверка локального временного файла";
            File localFile = new File(localTempFilePath);
            if (!localFile.isFile()) {
                throw new IllegalStateException("После скачивания локальный файл не найден: " + localTempFilePath);
            }
            sizeInBytes = localFile.length();
            AppLogger.info("Этап 3/5: файл сохранён локально. Размер: " + sizeInBytes
                    + " байт (на источнике: " + sourceSize + " байт).");
            if (sizeInBytes != sourceSize) {
                throw new IllegalStateException("Размер локального файла не совпадает с размером исходного: "
                        + sizeInBytes + " против " + sourceSize + " байт.");
            }

            // Этап 4. Загружаем локальный файл на целевой сервер.
            stage = "загрузка локального файла на целевой сервер";
            AppLogger.info("Этап 4/5: начинаем загрузку " + fileName + " на " + targetServer.getName()
                    + " по пути " + targetPath);
            SmbFileTransfer targetTransfer = new SmbFileTransfer(targetServer.getIp(),
                    targetServer.getSmbUser(), targetServer.getSmbPassword());
            targetTransfer.upload(localTempFilePath, targetPath, fileName);
            AppLogger.info("Этап 4/5: передача " + fileName + " на целевой сервер завершилась без ошибки.");

            // Этап 5. Проверяем, что файл появился на целевом сервере и имеет ожидаемый размер.
            stage = "проверка файла на целевом сервере после загрузки";
            AppLogger.info("Этап 5/5: проверяем наличие и размер " + fileName + " на целевом сервере...");
            if (!targetTransfer.exists(targetPath, fileName)) {
                throw new IllegalStateException("После загрузки файл не обнаружен на целевом сервере: "
                        + targetPath + fileName);
            }
            long targetSize = targetTransfer.getSize(targetPath, fileName);
            if (targetSize != sizeInBytes) {
                throw new IllegalStateException("Размер файла на целевом сервере не совпадает: "
                        + targetSize + " против " + sizeInBytes + " байт.");
            }
            AppLogger.info("Этап 5/5: файл подтверждён на целевом сервере. Размер: " + targetSize + " байт.");
            return new CopyResult(sizeInBytes, true);

        } catch (Exception e) {
            if (fallbackMessage != null && sizeInBytes > 0) {
                keepTemp = true;
                AppLogger.warn(fallbackMessage);
                return new CopyResult(sizeInBytes, false);
            }
            AppLogger.error("Ошибка копирования " + fileName + " на этапе «" + stage + "»; "
                    + "источник: " + (sourcePath == null ? "<не сформирован>" : sourcePath + fileName)
                    + "; локальный файл: " + localTempFilePath
                    + "; назначение: " + (targetPath == null ? safeServerPath(targetServer, folderName) + fileName : targetPath + fileName)
                    + ". Причина: " + e.getMessage());
            return new CopyResult(0, false);
        } finally {
            if (!keepTemp) {
                // Не удаляем ранее сохранённую в Temp копию, если повторная
                // отправка не смогла даже начать скачивание с источника.
                boolean preserveCached = hadCachedTemp && !downloadStarted;
                if (!preserveCached && cachedTempFile.exists() && !cachedTempFile.delete()) {
                    AppLogger.warn("Не удалось удалить временный файл: " + localTempFilePath);
                }
            }
        }
    }

    private static String safeServerPath(ServerInfo targetServer, String folderName) {
        try {
            return buildServerSmbPath(targetServer, folderName);
        } catch (Exception e) {
            return "<не удалось сформировать путь: " + e.getMessage() + ">";
        }
    }

    /** «Длинная» проверка — только перед началом крупных этапов обмена. */
    private static boolean checkServerAvailabilityThorough(ServerInfo server, String operation) {
        return checkServerAvailability(server, operation,
                () -> ServerAvailabilityChecker.isAvailableThorough(server));
    }

    /** «Короткая» — для промежуточных/повторных проверок в цикле. */
    private static boolean checkServerAvailabilityFast(ServerInfo server, String operation) {
        return checkServerAvailability(server, operation,
                () -> ServerAvailabilityChecker.isAvailable(server));
    }

    private static boolean checkServerAvailability(ServerInfo server, String operation,
                                                   java.util.function.BooleanSupplier probe) {
        if (server == null || isBlank(server.getIp())) {
            String name = server == null ? "неизвестный сервер" : server.getName();
            AppLogger.error("Невозможно выполнить " + operation
                    + ": у сервера " + name + " не заполнен IP-адрес.");
            return false;
        }
        AppLogger.info("Проверяем доступность компьютера " + server.getName()
                + " (" + server.getIp() + ") перед операцией: " + operation + ".");
        if (!probe.getAsBoolean()) {
            AppLogger.error("Компьютер " + server.getName() + " (" + server.getIp()
                    + ") недоступен по Ping. Операция отменена: " + operation + ".");
            return false;
        }
        AppLogger.info("Компьютер " + server.getName() + " (" + server.getIp()
                + ") доступен по Ping.");
        return true;
    }

    // ============================================================
    //  УТИЛИТЫ
    // ============================================================

    private static String exchangeSuffix(ServerInfo centralServer) {
        return centralServer.getExchangeSuffix().trim();
    }

    private static String batFileName(ServerInfo centralServer) {
        return "unload_" + exchangeSuffix(centralServer) + ".bat";
    }

    private static String prmFileName(ServerInfo centralServer) {
        return "aeparams_" + exchangeSuffix(centralServer) + ".prm";
    }

    private static String batRemotePath(ServerInfo centralServer) {
        return "c:\\ae\\" + batFileName(centralServer);
    }

    private static String prmRemotePath(ServerInfo centralServer) {
        return "c:\\ae\\" + prmFileName(centralServer);
    }

    private static String createUnloadBatContent(ServerInfo server, ServerInfo centralServer) {
        return "@echo off\r\n" +
                "chcp 1251 > nul\r\n" + // <-- Меняем кодовую страницу консоли на ANSI (Cp1251)
                "\"" + server.getProgram1CPath() + "\" config " +
                "/d\"" + server.getDatabasePath() + "\" /nAe /pAe " +
                "/@" + prmRemotePath(centralServer) + "\r\n";
    }

    private static String createUnloadPrmContent(String logFileName, String writeToString) {
        return "[General]\r\n" +
                "Output=c:\\ae\\Log\\" + logFileName + "\r\n" +
                "Quit=1\r\nAutoExchange=1\r\n[AutoExchange]\r\n" +
                "SharedMode=1\r\nWriteTo=" + writeToString + "\r\n";
    }

    private static String createPeripheryLoadBatContent(ServerInfo server, ServerInfo centralServer) {
        return "@echo off\r\n" +
                "\"" + server.getProgram1CPath() + "\" config " +
                "/d\"" + server.getDatabasePath() + "\" /nAe /pAe " +
                "/@" + prmRemotePath(centralServer) + "\r\n";
    }

    private static String createPeripheryLoadPrmContent(String logFileName, String readFrom) {
        return "[General]\r\n" +
                "Output=c:\\ae\\Log\\" + logFileName + "\r\n" +
                "Quit=1\r\nAutoExchange=1\r\n[AutoExchange]\r\n" +
                "SharedMode=1\r\nReadFrom=" + readFrom + "\r\n";
    }

    private static String createLoadPrmContent(String logFileName, String readFrom) {
        return "[General]\r\n" +
                "Output=c:\\ae\\Log\\" + logFileName + "\r\n" +
                "Quit=1\r\nAutoExchange=1\r\n[AutoExchange]\r\n" +
                "SharedMode=1\r\nReadFrom=" + readFrom + "\r\n";
    }

    private static String generateLogFileName(ServerInfo centralServer, String fromDbSign, String toDbSign) {
        String ts = new SimpleDateFormat("yyMMdd_HHmmss").format(new Date());
        String from = (fromDbSign == null) ? "" : fromDbSign.trim();
        String to = (toDbSign == null) ? "" : toDbSign.trim().replace(",", "_");
        return exchangeSuffix(centralServer) + "_" + ts + "-" + from + "-" + to + ".txt";
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    // ============================================================
    //  ПОВТОРЫ ЭТАПОВ (занятый конфигуратор, блокировка объекта)
    // ============================================================

    /** 1С сообщила «Объект заблокирован» — этап имеет смысл повторить. */
    private static boolean isLockedError(String message) {
        return message != null && message.toLowerCase(Locale.ROOT).contains("заблокирован");
    }

    /**
     * Ждёт освобождения запущенного приложением конфигуратора базы: его может
     * держать старый автообмен. Проверка повторяется раз в 20 секунд, всего до
     * {@link #BUSY_WAIT_LIMIT} раз. Возвращает {@code null}, если база
     * освободилась, иначе — причину, по которой ждать больше не имеет смысла.
     */
    private static String waitWhileBusy(ServerInfo processHost, ServerInfo subject, String stage) {
        for (int i = 1; i <= BUSY_WAIT_LIMIT; i++) {
            String busy = HangGuard.checkNoRunning(processHost, subject);
            if (busy == null) {
                if (i > 1) {
                    AppLogger.info("Конфигуратор базы освободился, продолжаем этап «" + stage + "».");
                }
                return null;
            }
            AppLogger.warn("Этап «" + stage + "» отложен: " + busy + ". Повтор через "
                    + (BUSY_RETRY_DELAY_MS / 1000) + " с (" + i + " из " + BUSY_WAIT_LIMIT + ").");
            if (!sleep(BUSY_RETRY_DELAY_MS)) {
                return busy;
            }
        }
        return "конфигуратор базы занят больше " + (BUSY_WAIT_LIMIT * BUSY_RETRY_DELAY_MS / 60000)
                + " минут";
    }

    /**
     * Повторы из-за блокировки объекта исчерпаны: уведомляем ответственного и,
     * если этап относится к конкретной ПБ, блокируем её автообмен.
     */
    private static ExchangeResult lockRetryFailed(ServerInfo subject, String stage, String lastError) {
        String reason = "этап «" + stage + "» не выполнен: «объект заблокирован» "
                + LOCK_RETRY_LIMIT + " повторов подряд";
        if (subject != null) {
            ProblemLog.write("БЛОКИРОВКА", subject, reason + " — автообмен ПБ заблокирован "
                    + "до ручного снятия. Последняя ошибка 1С: " + lastError);
            BlockedServers.block(subject, reason);
            AppLogger.error(reason + " — ПБ «" + subject.getName()
                    + "» заблокирована до ручного снятия.");
        } else {
            ProblemLog.write("БЛОКИРОВКА", null, reason + " — требуется вмешательство. "
                    + "Последняя ошибка 1С: " + lastError);
            AppLogger.error(reason + " — требуется вмешательство.");
        }
        return new ExchangeResult(false, reason);
    }

    /** Пауза перед повтором; {@code false} — поток прерван. */
    private static boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
