package aaaStart1COnRemoteComp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Автообмен выбранных периферийных баз.
 *
 * Планировщик работает в отдельном daemon-потоке, пока открыто приложение.
 * Для каждой включённой ПБ запускает полный обмен (выгрузка ЦБ → загрузка ПБ →
 * выгрузка ПБ → загрузка ЦБ), строго по одной базе за раз. Интервал берётся
 * из карточки ПБ (поле «Интервал обмена»), если не задан — 30 минут.
 * Выбор ПБ хранится в {@code D:\ae\Config\autoexchange.json}.
 *
 * Поведение при ошибках зависит от этапа: сбои этапов 1–3 повторяются через
 * 5 минут (не более 3 раз подряд), сбой этапа 4 — только в следующем цикле.
 */
public class AutoExchangeManager {

    private static final Path STATE_FILE = AppPaths.config().resolve("autoexchange.json");

    /** Задержка первого обмена после включения галочки — защита от мисклика. */
    private static final long FIRST_DELAY_MS = 5_000;
    /** Быстрый повтор при сбоях этапов 1–3. */
    private static final long QUICK_RETRY_MS = 5 * 60 * 1000;
    private static final int MAX_QUICK_RETRIES = 3;
    /** Период проверки сроков планировщиком. */
    private static final long TICK_MS = 2_000;

    private final Runnable uiRefresh;
    private final Path stateFile;
    private final Set<String> enabledIds = ConcurrentHashMap.newKeySet();
    /** Время последнего успешного обмена ПБ; срок считается как «оно + интервал из карточки». */
    private final Map<String, Long> lastSuccessAt = new ConcurrentHashMap<>();
    /** Время ближайшей попытки после ошибки или после включения галочки. */
    private final Map<String, Long> retryAt = new ConcurrentHashMap<>();
    private final Map<String, Integer> quickRetries = new ConcurrentHashMap<>();

    private volatile List<ServerInfo> servers = List.of();
    private Thread schedulerThread;

    public AutoExchangeManager(Runnable uiRefresh) {
        this(STATE_FILE, uiRefresh);
    }

    /** Конструктор с явным путём к файлу состояния (для проверок). */
    AutoExchangeManager(Path stateFile, Runnable uiRefresh) {
        this.stateFile = stateFile;
        this.uiRefresh = uiRefresh;
    }

    /** Обновляет снимок списка серверов (вызывается из UI-потока). */
    public void updateServers(List<ServerInfo> currentServers) {
        servers = new ArrayList<>(currentServers);
    }

    /** Читает сохранённый список ПБ. Вызывать после {@link #updateServers}. */
    public void load() {
        if (!Files.isRegularFile(stateFile)) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(stateFile, StandardCharsets.UTF_8)) {
            Type type = new TypeToken<List<String>>() {}.getType();
            List<String> ids = new Gson().fromJson(reader, type);
            if (ids == null) {
                return;
            }
            for (String id : ids) {
                if (id == null || id.isBlank()) {
                    continue;
                }
                ServerInfo server = findById(id.trim());
                if (server != null && !server.isCentral()) {
                    enabledIds.add(server.getId());
                    retryAt.put(server.getId(), System.currentTimeMillis() + FIRST_DELAY_MS);
                }
            }
            if (!enabledIds.isEmpty()) {
                AppLogger.info("Автообмен: восстановлен список ПБ (" + enabledIds.size() + "): "
                        + enabledNames());
            }
        } catch (Exception e) {
            AppLogger.warn("Автообмен: не удалось прочитать " + stateFile + ": " + e.getMessage());
        }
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

    public boolean hasEnabled() {
        return !enabledIds.isEmpty();
    }

    public int enabledCount() {
        return enabledIds.size();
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
            AppLogger.milestone("АВТООБМЕН: ПБ «" + server.getName()
                    + "» включена; первый обмен через 5 секунд (снимите галочку, чтобы отменить)");
        } else {
            enabledIds.remove(id);
            retryAt.remove(id);
            lastSuccessAt.remove(id);
            quickRetries.remove(id);
            AppLogger.info("АВТООБМЕН: ПБ «" + server.getName() + "» выключена");
        }
        save();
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
        save();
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

    private void tick() {
        if (enabledIds.isEmpty() || ExchangeService.isBusy()) {
            return;
        }
        long now = System.currentTimeMillis();
        ServerInfo next = null;
        long earliest = Long.MAX_VALUE;
        for (String id : enabledIds) {
            ServerInfo server = findById(id);
            if (server == null || server.isCentral()) {
                continue;
            }
            if (BlockedServers.isBlocked(server)) {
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
            if (due <= now && due < earliest) {
                earliest = due;
                next = server;
            }
        }
        if (next != null) {
            runFullExchange(next);
        }
    }

    /** Полный обмен одной ПБ: те же четыре этапа, что и ручной «Полный обмен». */
    private void runFullExchange(ServerInfo peripheral) {
        String id = peripheral.getId();
        if (BlockedServers.isBlocked(peripheral)) {
            AppLogger.warn("АВТООБМЕН: ПБ «" + peripheral.getName()
                    + "» заблокирована: " + BlockedServers.reason(peripheral));
            return;
        }
        // Страховка от частого повтора, если выполнение прервётся исключением.
        retryAt.put(id, System.currentTimeMillis() + QUICK_RETRY_MS);

        ServerInfo central = findCentral(peripheral);
        if (central == null) {
            scheduleFailure(peripheral, "не найдена центральная база", null);
            return;
        }
        if (!ServerAvailabilityChecker.isAvailable(peripheral)) {
            scheduleFailure(peripheral, "ПБ недоступна по Ping", null);
            return;
        }

        AppLogger.milestone("АВТООБМЕН: ПБ «" + peripheral.getName() + "» — старт полного обмена (4 этапа)");
        StageTimer.resetRegistry();
        long exchangeStarted = System.currentTimeMillis();
        try {
            ExchangeService.ExchangeResult result = ExchangeService.fullExchange(peripheral, central);
            if (!result.isSuccess()) {
                boolean busy = isBusyMessage(result.getMessage());
                scheduleFailure(peripheral, result.getMessage(), busy ? null : lastStage(peripheral));
                return;
            }

            quickRetries.remove(id);
            if (enabledIds.contains(id)) {
                lastSuccessAt.put(id, System.currentTimeMillis());
            }
            retryAt.remove(id);
            long seconds = (System.currentTimeMillis() - exchangeStarted) / 1000;
            AppLogger.milestone("АВТООБМЕН: ПБ «" + peripheral.getName()
                    + "» — успешно завершён за " + seconds + " с; следующий через "
                    + intervalMinutes(peripheral) + " мин");
        } catch (Exception e) {
            scheduleFailure(peripheral, "исключение: " + e.getMessage(), lastStage(peripheral));
        } finally {
            uiRefresh.run();
        }
    }

    /** Этап, на котором оборвался последний обмен ПБ. */
    private static ExchangeStage lastStage(ServerInfo peripheral) {
        ExchangeState state = ExchangeStateStore.get(peripheral);
        return state == null ? null : state.getStage();
    }

    /** Обмен не начался, потому что уже идёт другой (ручной или авто). */
    private static boolean isBusyMessage(String message) {
        return message != null && message.contains("Уже выполняется другой обмен");
    }

    /** Интервал автообмена ПБ в миллисекундах (из карточки, иначе 30 минут). */
    private static long intervalMs(ServerInfo server) {
        return server.getEffectiveIntervalMinutes() * 60_000L;
    }

    private static int intervalMinutes(ServerInfo server) {
        return server.getEffectiveIntervalMinutes();
    }

    /**
     * Планирует следующую попытку с учётом этапа сбоя.
     * Этапы 1–3 — быстрый повтор (до 3 раз), этап 4 — только следующий цикл.
     */
    private void scheduleFailure(ServerInfo peripheral, String message, ExchangeStage stage) {
        String id = peripheral.getId();
        if (BlockedServers.isBlocked(peripheral)) {
            AppLogger.warn("АВТООБМЕН: ПБ «" + peripheral.getName()
                    + "» заблокирована и требует ручного вмешательства: "
                    + BlockedServers.reason(peripheral));
            retryAt.remove(id);
            uiRefresh.run();
            return;
        }
        int retries = quickRetries.merge(id, 1, Integer::sum);
        boolean quick = stage != ExchangeStage.LOAD_TO_CENTER && retries <= MAX_QUICK_RETRIES;
        long delay = quick ? QUICK_RETRY_MS : intervalMs(peripheral);
        // ПБ могли выключить, пока шёл обмен: тогда следующий срок не нужен.
        if (enabledIds.contains(id)) {
            retryAt.put(id, System.currentTimeMillis() + delay);
        } else {
            retryAt.remove(id);
        }

        StringBuilder text = new StringBuilder("АВТООБМЕН: ПБ «").append(peripheral.getName())
                .append("» — ошибка");
        if (stage != null) {
            text.append(" на этапе ").append(stageLabel(stage));
        }
        text.append(": ").append(message == null || message.isBlank() ? "без описания" : message);
        text.append(". Следующая попытка через ")
                .append(quick ? "5 минут" : intervalMinutes(peripheral) + " минут")
                .append(quick ? " (быстрый повтор " + retries + " из " + MAX_QUICK_RETRIES + ")" : "");
        AppLogger.warn(text.toString());
        uiRefresh.run();
    }

    private static String stageLabel(ExchangeStage stage) {
        return switch (stage) {
            case UNLOAD_FROM_CENTER -> "1/4 — выгрузка ЦБ";
            case LOAD_TO_PERIPHERY -> "2/4 — загрузка в ПБ";
            case UNLOAD_FROM_PERIPHERY -> "3/4 — выгрузка ПБ";
            case LOAD_TO_CENTER -> "4/4 — загрузка в ЦБ";
        };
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

    private void save() {
        try {
            Files.createDirectories(stateFile.getParent());
            try (Writer writer = Files.newBufferedWriter(stateFile, StandardCharsets.UTF_8)) {
                new GsonBuilder().setPrettyPrinting().create()
                        .toJson(new ArrayList<>(enabledIds), writer);
            }
        } catch (IOException e) {
            AppLogger.warn("Автообмен: не удалось сохранить " + stateFile + ": " + e.getMessage());
        }
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }
}
