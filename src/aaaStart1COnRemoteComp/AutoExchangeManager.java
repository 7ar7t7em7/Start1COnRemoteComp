package aaaStart1COnRemoteComp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Автообмен выбранных периферийных баз.
 *
 * Планировщик работает в отдельном daemon-потоке, пока открыто приложение.
 * Полный обмен состоит из двух основных этапов: «выгрузка из ЦБ — загрузка
 * в ПБ» и «выгрузка из ПБ — загрузка в ЦБ». Каждый основной этап проходит
 * три шага: выгрузка из источника, отправка файла через локальный Temp и
 * загрузка в получателя. Перед каждым шагом и его повтором
 * проверяется доступность ПБ по Ping. Если ПБ недоступна, автообмен не
 * блокируется: он ждёт и проверяет Ping раз в минуту, а после появления связи
 * продолжает с того шага, на котором остановился. ЦБ при этом
 * считается доступной. Внутри одной ЦБ — строго по одной базе; ПБ разных ЦБ
 * могут обмениваться одновременно. Интервал берётся из карточки ПБ (поле
 * «Интервал обмена»), если не задан — 30 минут.
 *
 * Выбор ПБ не сохраняется: после запуска приложения автообмен выключен для
 * всех, пользователь включает его вручную. Ожидание Ping и незавершённый
 * основной этап тоже не сохраняются: после повторного включения обмен
 * начинается с первого основного этапа.
 *
 * После сбоя повтор начинается с упавшего шага, а не с начала основного
 * этапа: уже успешные выгрузка и отправка повторно не выполняются. Сбои
 * шагов выгрузки, отправки и загрузки в ПБ повторяются через 1 минуту (не
 * более 10 раз подряд), сбой загрузки в ЦБ — только в следующем цикле.
 * ПБ разных ЦБ обслуживаются параллельно, по одному воркеру на ЦБ.
 */
public class AutoExchangeManager {

    /** Задержка первого обмена после включения галочки — защита от мисклика. */
    private static final long FIRST_DELAY_MS = 5_000;
    /** Быстрый повтор при сбоях внутренних шагов 1–3. */
    private static final long QUICK_RETRY_MS = 60_000L;
    private static final int MAX_QUICK_RETRIES = 10;
    /** Ожидание Ping перед основным этапом: проверка раз в минуту. */
    private static final long PING_WAIT_MS = 60_000L;
    /** Пауза между двумя основными этапами, как в прежнем полном обмене. */
    private static final long MAIN_STAGE_PAUSE_MS = 2_000L;
    /** Период проверки сроков планировщиком. */
    private static final long TICK_MS = 2_000;

    private final Runnable uiRefresh;
    private final Set<String> enabledIds = ConcurrentHashMap.newKeySet();
    /** Время последнего успешного обмена ПБ; срок считается как «оно + интервал из карточки». */
    private final Map<String, Long> lastSuccessAt = new ConcurrentHashMap<>();
    /** Время ближайшей попытки после ошибки или после включения галочки. */
    private final Map<String, Long> retryAt = new ConcurrentHashMap<>();
    private final Map<String, Integer> quickRetries = new ConcurrentHashMap<>();
    /** Следующий основной этап незавершённого цикла; отсутствие — начинать с первого. */
    private final Map<String, MainStage> pendingStage = new ConcurrentHashMap<>();
    /** Шаг, с которого нужно продолжить основной этап после сбоя. */
    private final Map<String, ExchangeStage> pendingStep = new ConcurrentHashMap<>();
    /** ПБ, ожидающие появления Ping; блокировка при этом не применяется. */
    private final Set<String> waitingPing = ConcurrentHashMap.newKeySet();
    /** По одному исполнителю на ЦБ: ПБ одной ЦБ идут последовательно, разные ЦБ — параллельно. */
    private final Map<String, ExecutorService> centralWorkers = new ConcurrentHashMap<>();
    private final Set<String> runningCentrals = ConcurrentHashMap.newKeySet();
    private final Set<String> invalidSuffixWarned = ConcurrentHashMap.newKeySet();

    private volatile List<ServerInfo> servers = List.of();
    private Thread schedulerThread;

    public AutoExchangeManager(Runnable uiRefresh) {
        this.uiRefresh = uiRefresh;
    }

    /** Обновляет снимок списка серверов (вызывается из UI-потока). */
    public void updateServers(List<ServerInfo> currentServers) {
        servers = new ArrayList<>(currentServers);
    }

    /** Запускает поток планировщика. Повторный вызов ничего не делает. */
    public void start() {
        if (schedulerThread != null) {
            return;
        }
        schedulerThread = new Thread(this::schedulerLoop, "AutoExchangeScheduler");
        schedulerThread.setDaemon(true);
        schedulerThread.start();
        AppLogger.info("Автообмен: планировщик запущен (интервал — из карточки ПБ, по умолчанию "
                + ServerInfo.DEFAULT_INTERVAL_MINUTES + " мин; выбранных ПБ: " + enabledIds.size() + ")");
    }

    public boolean isEnabled(ServerInfo server) {
        return server != null && server.getId() != null && enabledIds.contains(server.getId());
    }

    /** true, если ПБ ждёт появления Ping перед основным этапом. */
    public boolean isWaitingForPing(ServerInfo server) {
        return server != null && server.getId() != null && waitingPing.contains(server.getId());
    }

    public boolean hasEnabled() {
        return !enabledIds.isEmpty();
    }

    public int enabledCount() {
        return enabledIds.size();
    }

    /**
     * Сколько секунд осталось до следующего запуска ПБ.
     * {@code -1} — автообмен ПБ выключен.
     */
    public long secondsUntilNextRun(ServerInfo server) {
        if (server == null || server.isCentral() || server.getId() == null
                || !enabledIds.contains(server.getId())) {
            return -1;
        }
        long now = System.currentTimeMillis();
        Long retry = retryAt.get(server.getId());
        if (retry != null) {
            return secondsUntil(retry, now);
        }
        Long last = lastSuccessAt.get(server.getId());
        if (last == null) {
            return 0;
        }
        long due = last + intervalMs(server);
        return secondsUntil(due, now);
    }

    /** Секунды до срока с округлением вверх: 4,9 с → 5 с, а не 4 с. */
    private static long secondsUntil(long due, long now) {
        return due <= now ? 0 : (due - now + 999) / 1000;
    }

    /** Включает или выключает автообмен для одной ПБ. */
    public void setEnabled(ServerInfo server, boolean enabled) {
        if (server == null || server.isCentral()) {
            return;
        }
        server.ensureId();
        String id = server.getId();
        if (enabled) {
            enabledIds.add(id);
            retryAt.put(id, System.currentTimeMillis() + FIRST_DELAY_MS);
            quickRetries.remove(id);
            pendingStage.remove(id);
            pendingStep.remove(id);
            waitingPing.remove(id);
            AppLogger.milestone("АВТООБМЕН: ПБ «" + server.getName()
                    + "» включена; первый обмен через 5 секунд (снимите галочку, чтобы отменить)");
        } else {
            enabledIds.remove(id);
            retryAt.remove(id);
            lastSuccessAt.remove(id);
            quickRetries.remove(id);
            pendingStage.remove(id);
            pendingStep.remove(id);
            waitingPing.remove(id);
            AppLogger.info("АВТООБМЕН: ПБ «" + server.getName() + "» выключена");
        }
    }

    /** Выключает автообмен для всех ПБ (безопасная остановка). */
    public void disableAll() {
        if (enabledIds.isEmpty()) {
            return;
        }
        String names = enabledNames();
        enabledIds.clear();
        retryAt.clear();
        lastSuccessAt.clear();
        quickRetries.clear();
        pendingStage.clear();
        pendingStep.clear();
        waitingPing.clear();
        AppLogger.milestone("АВТООБМЕН: остановлен для всех ПБ: " + names);
    }

    // ===== Планировщик =====

    private void schedulerLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(TICK_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                tick();
            } catch (Throwable t) {
                AppLogger.error("Автообмен: ошибка планировщика: " + t.getMessage());
            }
        }
    }

    private synchronized void tick() {
        if (enabledIds.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        // Для каждой свободной ЦБ выбираем ближайшую созревшую ПБ.
        Map<String, ServerInfo> nextByCentral = new HashMap<>();
        Map<String, Long> dueByCentral = new HashMap<>();
        for (String id : enabledIds) {
            ServerInfo server = findById(id);
            if (server == null || server.isCentral()) {
                continue;
            }
            if (BlockedServers.isBlocked(server)) {
                continue;
            }
            ServerInfo central = findCentral(server);
            if (central == null) {
                continue;
            }
            central.ensureId();
            String centralId = central.getId();
            if (!ExchangeService.hasValidExchangeSuffix(central)) {
                if (invalidSuffixWarned.add(centralId)) {
                    AppLogger.warn("АВТООБМЕН: у ЦБ «" + central.getName()
                            + "» не заполнен суффикс обмена — обмены этой ЦБ не запускаются.");
                }
                continue;
            }
            invalidSuffixWarned.remove(centralId);
            if (runningCentrals.contains(centralId)
                    || ExchangeService.isCentralBusy(central)) {
                continue;
            }
            // Срок читаем из карточки ПБ при каждой проверке: изменение интервала
            // в карточке действует сразу, без ожидания следующего цикла.
            long due;
            Long retry = retryAt.get(id);
            if (retry != null) {
                due = retry;
            } else {
                Long lastSuccess = lastSuccessAt.get(id);
                due = lastSuccess == null ? 0L : lastSuccess + intervalMs(server);
            }
            if (due <= now && due < dueByCentral.getOrDefault(centralId, Long.MAX_VALUE)) {
                dueByCentral.put(centralId, due);
                nextByCentral.put(centralId, server);
            }
        }
        for (Map.Entry<String, ServerInfo> entry : nextByCentral.entrySet()) {
            String centralId = entry.getKey();
            ServerInfo peripheral = entry.getValue();
            if (!runningCentrals.add(centralId)) {
                continue;
            }
            try {
                centralWorkers.computeIfAbsent(centralId, id -> Executors.newSingleThreadExecutor(r -> {
                    Thread thread = new Thread(r, "AutoExchange-" + id);
                    thread.setDaemon(true);
                    return thread;
                })).submit(() -> {
                    try {
                        runFullExchange(peripheral);
                    } catch (Throwable t) {
                        AppLogger.error("Автообмен: ошибка воркера ЦБ: " + t.getMessage());
                    } finally {
                        runningCentrals.remove(centralId);
                        tick();
                    }
                });
            } catch (RuntimeException e) {
                runningCentrals.remove(centralId);
                AppLogger.error("Автообмен: не удалось запустить воркер ЦБ: " + e.getMessage());
            }
        }
    }

    /**
     * Полный обмен одной ПБ: два основных этапа и проверка ПБ по Ping перед
     * каждым из них. Ожидание Ping не расходует попытки и не блокирует ПБ.
     */
    private void runFullExchange(ServerInfo peripheral) {
        String id = peripheral.getId();
        if (!enabledIds.contains(id)) {
            clearPending(id);
            return;
        }
        if (BlockedServers.isBlocked(peripheral)) {
            AppLogger.warn("АВТООБМЕН: ПБ «" + peripheral.getName()
                    + "» заблокирована: " + BlockedServers.reason(peripheral));
            clearPending(id);
            retryAt.remove(id);
            uiRefresh.run();
            return;
        }
        ServerInfo central = findCentral(peripheral);
        if (central == null) {
            MainStage current = pendingStage.getOrDefault(id,
                    MainStage.UNLOAD_CENTER_LOAD_PERIPHERY);
            clearPending(id);
            scheduleFailure(peripheral, "не найдена центральная база", current, null);
            return;
        }
        if (!ExchangeService.hasValidExchangeSuffix(central)) {
            clearPending(id);
            retryAt.remove(id);
            uiRefresh.run();
            return;
        }

        MainStage stage = pendingStage.getOrDefault(id,
                MainStage.UNLOAD_CENTER_LOAD_PERIPHERY);
        ExchangeStage step = pendingStep.get(id);
        boolean resuming = step != null && isStepOf(stage, step);
        if (!resuming) {
            step = firstStep(stage);
        }
        // Страховка от частого повтора, если выполнение прервётся исключением.
        retryAt.put(id, System.currentTimeMillis() + QUICK_RETRY_MS);
        long exchangeStarted = System.currentTimeMillis();
        if (resuming) {
            AppLogger.info("АВТООБМЕН: ПБ «" + peripheral.getName()
                    + "» — продолжаем основной этап «" + stage.getTitle()
                    + "» с шага «" + step.getTitle() + "»");
        } else if (stage == MainStage.UNLOAD_CENTER_LOAD_PERIPHERY) {
            AppLogger.milestone("АВТООБМЕН: ПБ «" + peripheral.getName()
                    + "» — старт полного обмена (2 основных этапа)");
        }
        try {
            while (true) {
                if (!enabledIds.contains(id)) {
                    clearPending(id);
                    return;
                }
                pendingStage.put(id, stage);
                pendingStep.put(id, step);
                // Проверка только перед началом (повтором) основного этапа.
                if (!ServerAvailabilityChecker.isAvailable(peripheral)) {
                    waitForPing(peripheral, stage);
                    return;
                }
                if (!enabledIds.contains(id)) {
                    clearPending(id);
                    return;
                }
                if (waitingPing.remove(id)) {
                    AppLogger.milestone("АВТООБМЕН: ПБ «" + peripheral.getName()
                            + "» — связь восстановлена; "
                            + (stage == MainStage.UNLOAD_CENTER_LOAD_PERIPHERY
                                    ? "запускаем" : "продолжаем")
                            + " основной этап «" + stage.getTitle() + "»");
                }
                if (BlockedServers.isBlocked(peripheral)) {
                    AppLogger.warn("АВТООБМЕН: ПБ «" + peripheral.getName()
                            + "» заблокирована: " + BlockedServers.reason(peripheral));
                    clearPending(id);
                    retryAt.remove(id);
                    return;
                }

                ExchangeService.ExchangeResult result = executeStep(step, peripheral, central);

                if (!enabledIds.contains(id)) {
                    // Пока шёл обмен, автообмен ПБ выключили (в т.ч. ручной «Стоп»).
                    clearPending(id);
                    return;
                }
                if (!result.isSuccess()) {
                    if (isBusyMessage(result.getMessage())) {
                        // ЦБ занята ручным обменом: это не ошибка ПБ, счётчик не увеличиваем.
                        retryAt.put(id, System.currentTimeMillis() + 2_000);
                        return;
                    }
                    if (result.getMessage() != null
                            && result.getMessage().contains("суффикс обмена")) {
                        // Суффикс убрали/не заполнили: не расходуем попытки и не блокируем ПБ.
                        clearPending(id);
                        retryAt.remove(id);
                        return;
                    }
                    if (isPeripheralPingFailure(peripheral, result.getMessage())) {
                        waitForPing(peripheral, stage);
                        return;
                    }
                    scheduleFailure(peripheral, result.getMessage(), stage, step);
                    return;
                }

                ExchangeStage nextStep = nextStep(step);
                if (nextStep != null) {
                    step = nextStep;
                    pendingStep.put(id, step);
                    continue;
                }

                if (stage == MainStage.UNLOAD_CENTER_LOAD_PERIPHERY) {
                    stage = MainStage.UNLOAD_PERIPHERY_LOAD_CENTER;
                    step = firstStep(stage);
                    pendingStage.put(id, stage);
                    pendingStep.put(id, step);
                    if (!pauseBetweenMainStages()) {
                        return;
                    }
                    continue;
                }

                clearPending(id);
                quickRetries.remove(id);
                lastSuccessAt.put(id, System.currentTimeMillis());
                retryAt.remove(id);
                long seconds = (System.currentTimeMillis() - exchangeStarted) / 1000;
                AppLogger.milestone("АВТООБМЕН: ПБ «" + peripheral.getName()
                        + "» — успешно завершён за " + seconds + " с; следующий через "
                        + intervalMinutes(peripheral) + " мин");
                return;
            }
        } catch (Exception e) {
            MainStage failedStage = pendingStage.getOrDefault(id,
                    MainStage.UNLOAD_CENTER_LOAD_PERIPHERY);
            ExchangeStage failedStep = pendingStep.get(id);
            scheduleFailure(peripheral, "исключение: " + e.getMessage(), failedStage,
                    failedStep == null ? lastStage(peripheral) : failedStep);
        } finally {
            uiRefresh.run();
        }
    }

    private static boolean isStepOf(MainStage stage, ExchangeStage step) {
        if (stage == MainStage.UNLOAD_CENTER_LOAD_PERIPHERY) {
            return step == ExchangeStage.UNLOAD_FROM_CENTER
                    || step == ExchangeStage.SEND_TO_PERIPHERY
                    || step == ExchangeStage.LOAD_TO_PERIPHERY;
        }
        return step == ExchangeStage.UNLOAD_FROM_PERIPHERY
                || step == ExchangeStage.SEND_TO_CENTER
                || step == ExchangeStage.LOAD_TO_CENTER;
    }

    private static ExchangeStage firstStep(MainStage stage) {
        return stage == MainStage.UNLOAD_CENTER_LOAD_PERIPHERY
                ? ExchangeStage.UNLOAD_FROM_CENTER
                : ExchangeStage.UNLOAD_FROM_PERIPHERY;
    }

    private static ExchangeStage nextStep(ExchangeStage step) {
        switch (step) {
            case UNLOAD_FROM_CENTER:
                return ExchangeStage.SEND_TO_PERIPHERY;
            case SEND_TO_PERIPHERY:
                return ExchangeStage.LOAD_TO_PERIPHERY;
            case UNLOAD_FROM_PERIPHERY:
                return ExchangeStage.SEND_TO_CENTER;
            case SEND_TO_CENTER:
                return ExchangeStage.LOAD_TO_CENTER;
            default:
                return null;
        }
    }

    private static ExchangeService.ExchangeResult executeStep(ExchangeStage step,
            ServerInfo peripheral, ServerInfo central) {
        switch (step) {
            case UNLOAD_FROM_CENTER:
                return ExchangeService.unloadCenterDataForPeriphery(peripheral, central);
            case SEND_TO_PERIPHERY:
                return ExchangeService.sendCenterFileToPeriphery(peripheral, central);
            case LOAD_TO_PERIPHERY:
                return ExchangeService.loadToPeripheryOnly(peripheral, central);
            case UNLOAD_FROM_PERIPHERY:
                return ExchangeService.unloadFromPeripheryOnly(peripheral, central);
            case SEND_TO_CENTER:
                return ExchangeService.sendPeripheryFileToCenter(peripheral, central);
            case LOAD_TO_CENTER:
                return ExchangeService.loadToCenterOnly(central, peripheral);
            default:
                return new ExchangeService.ExchangeResult(false,
                        "Неизвестный шаг автообмена: " + step);
        }
    }

    /** Внутренний шаг, на котором оборвался последний обмен ПБ. */
    private static ExchangeStage lastStage(ServerInfo peripheral) {
        ExchangeState state = ExchangeStateStore.get(peripheral);
        return state == null ? null : state.getStage();
    }

    /** Переводит ПБ в ожидание Ping; попытки и блокировка не расходуются. */
    private void waitForPing(ServerInfo peripheral, MainStage stage) {
        String id = peripheral.getId();
        if (!enabledIds.contains(id)) {
            clearPending(id);
            return;
        }
        pendingStage.put(id, stage);
        if (waitingPing.add(id)) {
            AppLogger.warn("АВТООБМЕН: ПБ «" + peripheral.getName()
                    + "» — недоступна по Ping; ждём связи для основного этапа «"
                    + stage.getTitle() + "», проверка раз в минуту (без блокировки).");
        }
        retryAt.put(id, System.currentTimeMillis() + PING_WAIT_MS);
        uiRefresh.run();
    }

    /** Забывает незавершённый основной этап (успех, отключение, смена настроек). */
    private void clearPending(String id) {
        pendingStage.remove(id);
        pendingStep.remove(id);
        waitingPing.remove(id);
    }

    /**
     * Сбой из-за пропажи самой ПБ по Ping. Сообщение может быть как в
     * результате операции, так и в сохранённом состоянии этапа. Ошибки
     * центрального компьютера сюда не относятся: ЦБ отдельно не ждём.
     */
    private static boolean isPeripheralPingFailure(ServerInfo peripheral, String message) {
        if (isPeripheralPingMessage(message)) {
            return true;
        }
        ExchangeState state = ExchangeStateStore.get(peripheral);
        return state != null && isPeripheralPingMessage(state.getMessage());
    }

    private static boolean isPeripheralPingMessage(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("пб недоступна по ping")
                || lower.contains("периферийный компьютер недоступен по ping")
                || lower.contains("один из компьютеров недоступен по ping");
    }

    /** Пауза перед вторым основным этапом; false — поток был прерван. */
    private static boolean pauseBetweenMainStages() {
        try {
            Thread.sleep(MAIN_STAGE_PAUSE_MS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Обмен не начался, потому что ЦБ уже занята (ручным или авто). */
    private static boolean isBusyMessage(String message) {
        return message != null && message.toLowerCase(java.util.Locale.ROOT)
                .contains("уже выполняется обмен");
    }

    /** Интервал автообмена ПБ в миллисекундах (из карточки, иначе 30 минут). */
    private static long intervalMs(ServerInfo server) {
        return server.getEffectiveIntervalMinutes() * 60_000L;
    }

    private static int intervalMinutes(ServerInfo server) {
        return server.getEffectiveIntervalMinutes();
    }

    /**
     * Планирует следующую попытку с учётом внутреннего шага сбоя.
     * Шаги 1–3 — быстрый повтор через минуту, до 10 раз; после 10 неудач
     * автообмен ПБ блокируется. Шаг 4 — только следующий цикл.
     */
    private void scheduleFailure(ServerInfo peripheral, String message, MainStage mainStage,
            ExchangeStage stage) {
        String id = peripheral.getId();
        if (BlockedServers.isBlocked(peripheral)) {
            AppLogger.warn("АВТООБМЕН: ПБ «" + peripheral.getName()
                    + "» заблокирована и требует ручного вмешательства: "
                    + BlockedServers.reason(peripheral));
            retryAt.remove(id);
            clearPending(id);
            uiRefresh.run();
            return;
        }
        int retries = quickRetries.merge(id, 1, Integer::sum);
        boolean quick = stage != ExchangeStage.LOAD_TO_CENTER && retries <= MAX_QUICK_RETRIES;

        if (stage != ExchangeStage.LOAD_TO_CENTER && retries > MAX_QUICK_RETRIES) {
            String reason = MAX_QUICK_RETRIES + " неудачных попыток автообмена подряд"
                    + (mainStage == null ? ""
                            : " (основной этап «" + mainStage.getTitle() + "»)");
            if (enabledIds.contains(id)) {
                BlockedServers.block(peripheral, reason);
                ProblemLog.write("БЛОКИРОВКА", peripheral, reason + ". Последняя ошибка: " + message);
                AppLogger.error("АВТООБМЕН: ПБ «" + peripheral.getName()
                        + "» заблокирована: " + reason + ".");
            }
            quickRetries.remove(id);
            retryAt.remove(id);
            clearPending(id);
            uiRefresh.run();
            return;
        }

        long delay = quick ? QUICK_RETRY_MS : intervalMs(peripheral);
        // ПБ могли выключить, пока шёл обмен: тогда следующий срок не нужен.
        if (enabledIds.contains(id)) {
            retryAt.put(id, System.currentTimeMillis() + delay);
        } else {
            retryAt.remove(id);
        }

        StringBuilder text = new StringBuilder("АВТООБМЕН: ПБ «").append(peripheral.getName())
                .append("» — ошибка");
        if (mainStage != null) {
            text.append(" на основном этапе «").append(mainStage.getTitle()).append("»");
        }
        text.append(": ").append(message == null || message.isBlank() ? "без описания" : message);
        text.append(". Следующая попытка через ")
                .append(quick ? "1 минуту" : intervalMinutes(peripheral) + " минут")
                .append(quick ? " (быстрый повтор " + retries + " из " + MAX_QUICK_RETRIES + ")" : "");
        AppLogger.warn(text.toString());
        uiRefresh.run();
    }

    // ===== Вспомогательное =====

    private ServerInfo findById(String id) {
        for (ServerInfo server : servers) {
            if (server != null && id.equals(server.getId())) {
                return server;
            }
        }
        return null;
    }

    private ServerInfo findCentral(ServerInfo peripheral) {
        String parent = normalize(peripheral.getParentName());
        for (ServerInfo server : servers) {
            if (server != null && server.isCentral()
                    && normalize(server.getName()).equalsIgnoreCase(parent)) {
                return server;
            }
        }
        return null;
    }

    private String enabledNames() {
        StringBuilder sb = new StringBuilder();
        for (String id : enabledIds) {
            ServerInfo server = findById(id);
            if (server == null) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append("«").append(server.getName()).append("»");
        }
        return sb.toString();
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }

    /** Два основных этапа автообмена; внутри каждого — три шага через Temp. */
    private enum MainStage {
        UNLOAD_CENTER_LOAD_PERIPHERY("выгрузка из ЦБ — загрузка в ПБ"),
        UNLOAD_PERIPHERY_LOAD_CENTER("выгрузка из ПБ — загрузка в ЦБ");

        private final String title;

        MainStage(String title) {
            this.title = title;
        }

        String getTitle() {
            return title;
        }
    }
}
