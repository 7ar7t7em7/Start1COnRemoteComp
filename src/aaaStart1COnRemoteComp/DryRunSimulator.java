package aaaStart1COnRemoteComp;

import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Сухой прогон расписания обменов в режиме {@code simulate}: виртуальное время,
 * без запуска 1С и без сети.
 *
 * Модель: у каждой ПБ свой интервал обмена (по умолчанию 30 минут); ПБ, у которых
 * наступил срок, накапливаются в батч в течение настраиваемого окна. Батч
 * обслуживается одним запуском конфигуратора ЦБ на выгрузку ({@code WriteTo=список})
 * и одним на загрузку ({@code ReadFrom=список}); между ними выполняются загрузка
 * и выгрузка на каждой ПБ (не более {@code maxParallelPeripheryOperations}
 * одновременно). Только одна ЦБ, все ПБ доступны, заливки конфигурации нет —
 * это сценарий первого прогона из HANDOFF_schedule_dryrun.md, раздел 4.
 *
 * Результаты пишутся только в {@code LogForDryTest}: журнал, CSV событий и сводка.
 * Конфигурация серверов читается из {@code 1c_servers.json} только на чтение.
 */
public class DryRunSimulator {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final DryRunSettings settings;
    private final LocalDateTime virtualStart;

    private ServerInfo center;
    private List<PbSchedule> peripheries;
    private DryRunReport report;

    private long now;
    private long centerFreeAt;
    private int batchNumber;
    private int maxQueueLength;
    private int totalBatchSize;
    private final Map<Integer, Integer> batchSizeHistogram = new TreeMap<>();

    private int centerUnloadRuns;
    private int centerLoadRuns;
    private int peripheryLoadRuns;
    private int peripheryUnloadRuns;
    private long centerUnloadBusySeconds;
    private long centerLoadBusySeconds;
    private long totalDelaySeconds;
    private long maxDelaySeconds;
    private String maxDelayPeriphery = "";

    private long wallStartNanos;
    private long lastProgressHour = -1;

    public DryRunSimulator(DryRunSettings settings) {
        this.settings = settings;
        this.virtualStart = settings.getVirtualStart();
    }

    public static void main(String[] args) {
        if (args.length == 1 && ("--help".equals(args[0]) || "-h".equals(args[0]))) {
            System.out.println(DryRunSettings.usage());
            return;
        }
        DryRunSettings settings;
        try {
            settings = DryRunSettings.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("Ошибка параметров: " + e.getMessage());
            System.err.println();
            System.err.println(DryRunSettings.usage());
            System.exit(2);
            return;
        }
        try {
            new DryRunSimulator(settings).run();
        } catch (IOException e) {
            System.err.println("Сухой прогон не выполнен: " + e.getMessage());
            System.exit(1);
        }
    }

    /** Выполняет прогон: планирование, симуляция и запись результатов. */
    public void run() throws IOException {
        List<ServerInfo> servers = loadServers(settings.getServersPath());
        center = findCenter(servers);
        peripheries = collectPeripheries(servers, center);
        initSchedule();
        validateSchedule();

        System.out.println("Сухой прогон: ЦБ «" + center.getName() + "», ПБ " + peripheries.size()
                + ", горизонт " + formatDuration(settings.getHorizonMinutes() * 60L)
                + ", интервал по умолчанию " + settings.getIntervalMinutes() + " мин, seed "
                + settings.getSeed());
        System.out.println("Каталог результатов: " + settings.getOutputDir().toAbsolutePath());

        LocalDateTime runStartedAt = LocalDateTime.now();
        try (DryRunReport report = new DryRunReport(settings, runStartedAt)) {
            this.report = report;
            writeHeader();
            wallStartNanos = System.nanoTime();
            simulate();
            Path summary = report.writeSummary(buildSummary());
            System.out.println();
            System.out.println("Готово. Журнал: " + report.getLogPath());
            System.out.println("События (CSV):   " + report.getCsvPath());
            System.out.println("Сводка:          " + summary);
        } finally {
            this.report = null;
        }
    }

    // ===== Входные данные =====

    /** Читает список серверов только на чтение: без ensureId и без сохранения файла. */
    private static List<ServerInfo> loadServers(Path path) throws IOException {
        if (!Files.isRegularFile(path)) {
            throw new IOException("Файл конфигурации серверов не найден: " + path);
        }
        Type listType = new TypeToken<List<ServerInfo>>() {}.getType();
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            List<ServerInfo> servers = new Gson().fromJson(reader, listType);
            return servers == null ? new ArrayList<>() : servers;
        } catch (JsonSyntaxException e) {
            throw new IOException("Файл " + path + " повреждён: " + e.getMessage(), e);
        }
    }

    /** Находит центральную базу по имени; при отсутствии перечисляет доступные. */
    private ServerInfo findCenter(List<ServerInfo> servers) throws IOException {
        for (ServerInfo server : servers) {
            if (server != null && server.isCentral()
                    && normalize(server.getName()).equalsIgnoreCase(normalize(settings.getCenterName()))) {
                return server;
            }
        }
        StringBuilder message = new StringBuilder();
        message.append("Центральная база «").append(settings.getCenterName())
                .append("» не найдена в ").append(settings.getServersPath()).append("\n");
        message.append("Доступные центральные базы:\n");
        for (ServerInfo server : servers) {
            if (server == null || !server.isCentral()) {
                continue;
            }
            message.append("  «").append(server.getName()).append("» — ")
                    .append(countPeripheries(servers, server)).append(" ПБ\n");
        }
        message.append("Укажите нужную: --center=\"Имя ЦБ\"");
        throw new IOException(message.toString());
    }

    private static int countPeripheries(List<ServerInfo> servers, ServerInfo center) {
        int count = 0;
        for (ServerInfo server : servers) {
            if (server != null && !server.isCentral()
                    && normalize(server.getParentName()).equalsIgnoreCase(normalize(center.getName()))) {
                count++;
            }
        }
        return count;
    }

    /** Периферийные базы выбранной ЦБ в порядке файла конфигурации. */
    private List<PbSchedule> collectPeripheries(List<ServerInfo> servers, ServerInfo center) throws IOException {
        List<PbSchedule> result = new ArrayList<>();
        int index = 0;
        for (ServerInfo server : servers) {
            if (server == null || server.isCentral()) {
                continue;
            }
            if (normalize(server.getParentName()).equalsIgnoreCase(normalize(center.getName()))) {
                PbSchedule pb = new PbSchedule(server, index++);
                // Интервал — из карточки ПБ; если не задан, действует --interval.
                int minutes = server.getIntervalMinutes() > 0
                        ? server.getIntervalMinutes() : settings.getIntervalMinutes();
                pb.intervalSeconds = minutes * 60L;
                result.add(pb);
            }
        }
        if (result.isEmpty()) {
            throw new IOException("У центральной базы «" + center.getName()
                    + "» нет периферийных баз в " + settings.getServersPath());
        }
        return result;
    }

    /**
     * Стартовое расписание. При «лесенке» первые сроки ПБ разнесены по интервалу,
     * чтобы прогон начинался с ровного ритма, а не с одновременного всплеска.
     */
    private void initSchedule() {
        int count = peripheries.size();
        for (PbSchedule pb : peripheries) {
            long offset = settings.isStaggeredStart()
                    ? pb.intervalSeconds * (pb.index + 1) / count
                    : pb.intervalSeconds;
            pb.nextDue = offset;
            pb.lastDone = offset - pb.intervalSeconds;
        }
    }

    /** Окно батча должно быть меньше интервала каждой ПБ, иначе батчи не закрываются. */
    private void validateSchedule() throws IOException {
        long windowSeconds = settings.getBatchWindowMinutes() * 60L;
        for (PbSchedule pb : peripheries) {
            if (pb.intervalSeconds <= windowSeconds) {
                throw new IOException("Окно батча (" + settings.getBatchWindowMinutes()
                        + " мин) должно быть меньше интервала ПБ «" + pb.name() + "» ("
                        + pb.intervalSeconds / 60 + " мин). Уменьшите --batch или увеличьте интервал.");
            }
        }
    }

    // ===== Симуляция =====

    private void simulate() throws IOException {
        long horizonSeconds = settings.getHorizonMinutes() * 60L;
        long windowSeconds = settings.getBatchWindowMinutes() * 60L;

        report.event(new DryRunEvent(0, "RUN_START", center.getName(), "",
                "горизонт " + formatDuration(horizonSeconds)
                        + ", интервал по умолчанию " + settings.getIntervalMinutes() + " мин"
                        + ", окно батча " + settings.getBatchWindowMinutes() + " мин"
                        + ", seed " + settings.getSeed()));
        report.blankLine();

        Batch batch = null;
        while (true) {
            long nextDue = Long.MAX_VALUE;
            for (PbSchedule pb : peripheries) {
                if (!pb.inBatch && pb.nextDue < nextDue) {
                    nextDue = pb.nextDue;
                }
            }
            long closeAt = batch == null ? Long.MAX_VALUE : batch.closeAt;
            long next = Math.min(nextDue, closeAt);
            if (next > horizonSeconds) {
                break;
            }
            if (batch != null && closeAt <= nextDue) {
                processBatch(batch);
                batch = null;
                continue;
            }

            // Наступил срок обмена одной или нескольких ПБ: накапливаем батч.
            now = Math.max(now, next);
            for (PbSchedule pb : peripheries) {
                if (pb.inBatch || pb.nextDue > now) {
                    continue;
                }
                long lateness = now - pb.nextDue;
                pb.inBatch = true;
                if (batch == null) {
                    // Батч, открытый перед горизонтом, закрывается не позже горизонта.
                    batch = new Batch(now, Math.min(now + windowSeconds, horizonSeconds));
                    report.event(new DryRunEvent(now, "BATCH_OPEN", center.getName(), "",
                            "окно " + settings.getBatchWindowMinutes() + " мин"));
                }
                batch.pbs.add(pb);
                report.event(new DryRunEvent(now, "PB_DUE", center.getName(), pb.name(),
                        "план " + timeOf(pb.nextDue)
                                + (lateness > 0 ? ", ожидание " + formatDuration(lateness) : "")));
            }
            if (batch != null) {
                maxQueueLength = Math.max(maxQueueLength, queueLengthAt(now));
                if (batch.pbs.size() >= settings.getMaxBatchSize()) {
                    // Достигнут предел размера — закрываем батч досрочно.
                    batch.closeAt = now;
                    processBatch(batch);
                    batch = null;
                }
            }
        }
        if (batch != null) {
            processBatch(batch);
        }

        pace(now);
        report.event(new DryRunEvent(now, "RUN_END", center.getName(), "",
                "виртуальное время " + timeOf(now) + ", обменов " + totalExchanges()));
    }

    /** Обслуживание батча: одна выгрузка ЦБ, ПБ, одна загрузка ЦБ. */
    private void processBatch(Batch batch) throws IOException {
        batch.pbs.sort(Comparator.comparingLong(pb -> pb.nextDue));
        int count = batch.pbs.size();
        batchNumber++;

        long closeAt = Math.max(now, batch.closeAt);
        long unloadStart = Math.max(centerFreeAt, closeAt);
        pace(unloadStart);
        printProgress(unloadStart);

        List<DryRunEvent> events = new ArrayList<>();
        events.add(new DryRunEvent(closeAt, "BATCH_CLOSE", center.getName(), "",
                "батч №" + batchNumber + ", ПБ " + count + ": " + composition(batch)
                        + " (порядок — по долгу)"));

        int launch = settings.getConfiguratorLaunchSeconds();
        long unloadEnd = unloadStart + settings.getCenterUnloadSeconds() + launch;
        events.add(new DryRunEvent(unloadStart, "CENTER_UNLOAD_START", center.getName(), "",
                "WriteTo=" + signs(batch) + ", 1 запуск конфигуратора"));
        events.add(new DryRunEvent(unloadEnd, "CENTER_UNLOAD_END", center.getName(), "",
                "длительность " + formatDuration(unloadEnd - unloadStart)));
        centerUnloadRuns++;
        centerUnloadBusySeconds += unloadEnd - unloadStart;

        int parallel = settings.getMaxParallelPeripheryOperations();
        long peripherySlot = settings.getPeripheryLoadSeconds() + settings.getPeripheryUnloadSeconds();
        long lastReady = unloadEnd;
        for (int i = 0; i < count; i++) {
            PbSchedule pb = batch.pbs.get(i);
            long group = i / (long) parallel;
            long loadStart = unloadEnd + group * peripherySlot;
            long loadEnd = loadStart + settings.getPeripheryLoadSeconds();
            long unloadEndPb = loadEnd + settings.getPeripheryUnloadSeconds();

            events.add(new DryRunEvent(loadStart, "PB_LOAD_START", center.getName(), pb.name(),
                    "файл " + centerUnloadFile(pb)));
            events.add(new DryRunEvent(loadEnd, "PB_LOAD_END", center.getName(), pb.name(),
                    "длительность " + formatDuration(loadEnd - loadStart)));
            events.add(new DryRunEvent(loadEnd, "PB_UNLOAD_START", center.getName(), pb.name(),
                    "файл " + peripheryUnloadFile(pb)));
            events.add(new DryRunEvent(unloadEndPb, "PB_UNLOAD_END", center.getName(), pb.name(),
                    "длительность " + formatDuration(unloadEndPb - loadEnd)));

            peripheryLoadRuns++;
            peripheryUnloadRuns++;
            lastReady = Math.max(lastReady, unloadEndPb);
        }

        long loadStart = Math.max(lastReady, centerFreeAt);
        long loadEnd = loadStart + (long) settings.getCenterLoadPerPeripherySeconds() * count + launch;
        events.add(new DryRunEvent(loadStart, "CENTER_LOAD_START", center.getName(), "",
                "ReadFrom=" + signs(batch) + ", 1 запуск конфигуратора"));
        events.add(new DryRunEvent(loadEnd, "CENTER_LOAD_END", center.getName(), "",
                "длительность " + formatDuration(loadEnd - loadStart)));
        centerLoadRuns++;
        centerLoadBusySeconds += loadEnd - loadStart;

        for (PbSchedule pb : batch.pbs) {
            long due = pb.nextDue;
            long delay = Math.max(0, loadEnd - due);
            pb.exchanges++;
            pb.maxDelay = Math.max(pb.maxDelay, delay);
            if (pb.lastDone > 0) {
                long gap = loadEnd - pb.lastDone;
                pb.totalGap += gap;
                pb.maxGap = Math.max(pb.maxGap, gap);
            }
            pb.lastDone = loadEnd;
            // Плановая сетка: следующий срок считается от планового, а не от завершения,
            // иначе каждый цикл добавляет к интервалу собственную длительность.
            pb.nextDue = due + pb.intervalSeconds;
            pb.inBatch = false;

            totalDelaySeconds += delay;
            if (delay > maxDelaySeconds) {
                maxDelaySeconds = delay;
                maxDelayPeriphery = pb.name();
            }
            events.add(new DryRunEvent(loadEnd, "EXCHANGE_DONE", center.getName(), pb.name(),
                    "задержка " + formatDuration(delay) + ", следующий обмен " + timeOf(pb.nextDue)));
        }

        // Операции разных ПБ идут параллельно, поэтому события одной пачки
        // сортируем по виртуальному времени (сортировка устойчивая).
        events.sort(Comparator.comparingLong(DryRunEvent::offsetSeconds));
        for (DryRunEvent event : events) {
            report.event(event);
        }

        totalBatchSize += count;
        batchSizeHistogram.merge(count, 1, Integer::sum);
        centerFreeAt = loadEnd;
        now = loadEnd;
        maxQueueLength = Math.max(maxQueueLength, queueLengthAt(now));
    }

    private int queueLengthAt(long at) {
        int waiting = 0;
        for (PbSchedule pb : peripheries) {
            if (pb.nextDue <= at) {
                waiting++;
            }
        }
        return waiting;
    }

    /**
     * Выдерживает паузу, чтобы виртуальное время шло с заданным ускорением.
     * При ускорении 3600 прогон суток занимает около 24 секунд.
     */
    private void pace(long virtualOffset) {
        if (settings.getAcceleration() <= 0) {
            return;
        }
        long target = wallStartNanos + (virtualOffset * 1_000_000_000L) / settings.getAcceleration();
        long sleepMillis = (target - System.nanoTime()) / 1_000_000L;
        if (sleepMillis > 0) {
            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Печатает прогресс в консоль при переходе на следующий час виртуального времени. */
    private void printProgress(long virtualOffset) {
        long hour = virtualOffset / 3600;
        if (hour <= lastProgressHour) {
            return;
        }
        lastProgressHour = hour;
        long horizon = settings.getHorizonMinutes() * 60L;
        long percent = horizon == 0 ? 100 : Math.min(100, Math.round(100.0 * virtualOffset / horizon));
        System.out.printf("  %s  прошло %s из %s (%d%%)%n",
                timeOf(virtualOffset), formatDuration(virtualOffset), formatDuration(horizon), percent);
    }

    private int totalExchanges() {
        int total = 0;
        for (PbSchedule pb : peripheries) {
            total += pb.exchanges;
        }
        return total;
    }

    // ===== Журнал и сводка =====

    private void writeHeader() throws IOException {
        report.note("Сухой прогон расписания обменов (режим simulate)");
        report.note("Все времена виртуальные. 1С не запускается, сеть не используется, zip не копируются.");
        report.blankLine();
        report.note("Конфигурация серверов: " + settings.getServersPath() + " (только чтение)");
        report.note("ЦБ: «" + center.getName() + "»" + signPart(center));
        report.note("ПБ (" + peripheries.size() + "): " + peripheryList());
        report.note("Виртуальное начало: " + timeOf(0));
        report.note("Горизонт: " + formatDuration(settings.getHorizonMinutes() * 60L)
                + " (" + settings.getHorizonMinutes() + " мин)");
        report.note("Интервал обмена: " + settings.getIntervalMinutes()
                + " мин по умолчанию (индивидуальный — из карточки ПБ); окно батча: "
                + settings.getBatchWindowMinutes()
                + " мин; параллельных операций ПБ: " + settings.getMaxParallelPeripheryOperations());
        String customIntervals = customIntervals();
        if (!customIntervals.isEmpty()) {
            report.note("Индивидуальные интервалы: " + customIntervals);
        }
        report.note("Оценки длительностей: запуск конфигуратора " + settings.getConfiguratorLaunchSeconds()
                + " с, выгрузка ЦБ " + settings.getCenterUnloadSeconds()
                + " с, загрузка в ПБ " + settings.getPeripheryLoadSeconds()
                + " с, выгрузка ПБ " + settings.getPeripheryUnloadSeconds()
                + " с, загрузка ЦБ " + settings.getCenterLoadPerPeripherySeconds() + " с на ПБ");
        report.note("Seed: " + settings.getSeed() + " (повторный запуск даёт те же CSV и сводку)");
        report.blankLine();
    }

    private String buildSummary() {
        long horizonSeconds = settings.getHorizonMinutes() * 60L;
        int exchanges = totalExchanges();
        int runs = centerUnloadRuns + centerLoadRuns + peripheryLoadRuns + peripheryUnloadRuns;
        long centerBusy = centerUnloadBusySeconds + centerLoadBusySeconds;
        int plannedTotal = 0;
        for (PbSchedule pb : peripheries) {
            plannedTotal += (int) (horizonSeconds / pb.intervalSeconds);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Сухой прогон расписания обменов — сводка\n");
        sb.append("========================================\n\n");
        sb.append("Виртуальное время: ").append(timeOf(0)).append(" — ").append(timeOf(now)).append('\n');
        sb.append("Режим: simulate (1С не запускается, сеть не используется)\n");
        sb.append("ЦБ: «").append(center.getName()).append("»\n");
        sb.append("Периферийных баз: ").append(peripheries.size()).append('\n');
        sb.append("Горизонт: ").append(formatDuration(horizonSeconds)).append('\n');
        sb.append("Интервал по умолчанию: ").append(settings.getIntervalMinutes()).append(" мин\n");
        sb.append("Окно батча: ").append(settings.getBatchWindowMinutes()).append(" мин\n");
        sb.append("Seed: ").append(settings.getSeed()).append("\n\n");

        sb.append("Обмены\n------\n");
        sb.append("Всего обменов: ").append(exchanges).append('\n');
        sb.append("План по интервалам ПБ: ").append(plannedTotal).append(" обменов\n");
        sb.append("По периферийным базам:\n");
        for (PbSchedule pb : peripheries) {
            sb.append("  ").append(pbLabel(pb)).append(": ").append(pb.exchanges).append(" обменов")
                    .append("; интервал ").append(pb.intervalSeconds / 60).append(" мин");
            if (pb.exchanges > 0) {
                long gaps = pb.exchanges - 1;
                sb.append("; интервал средний ").append(gaps > 0 ? formatDuration(pb.totalGap / gaps) : "—")
                        .append(", максимальный ").append(gaps > 0 ? formatDuration(pb.maxGap) : "—")
                        .append("; максимальная задержка ").append(formatDuration(pb.maxDelay))
                        .append("; последний обмен ").append(timeOf(pb.lastDone));
            }
            sb.append('\n');
        }
        sb.append('\n');

        sb.append("Батчи и запуски конфигуратора\n-----------------------------\n");
        sb.append("Батчей: ").append(batchNumber);
        if (batchNumber > 0) {
            sb.append("; средний размер: ").append(String.format("%.2f", totalBatchSize / (double) batchNumber));
        }
        sb.append('\n');
        sb.append("Размер батча: ");
        boolean first = true;
        for (Map.Entry<Integer, Integer> entry : batchSizeHistogram.entrySet()) {
            if (!first) {
                sb.append(", ");
            }
            sb.append(entry.getKey()).append(" ПБ — ").append(entry.getValue());
            first = false;
        }
        sb.append('\n');
        sb.append("Запусков конфигуратора: ").append(runs).append('\n');
        sb.append("  ЦБ: ").append(centerUnloadRuns + centerLoadRuns)
                .append(" (выгрузка ").append(centerUnloadRuns)
                .append(", загрузка ").append(centerLoadRuns).append(")\n");
        sb.append("  ПБ: ").append(peripheryLoadRuns + peripheryUnloadRuns)
                .append(" (загрузка ").append(peripheryLoadRuns)
                .append(", выгрузка ").append(peripheryUnloadRuns).append(")\n");
        if (horizonSeconds > 0) {
            sb.append("  в среднем за час: ")
                    .append(String.format("%.1f", runs * 3600.0 / horizonSeconds)).append('\n');
        }
        sb.append('\n');

        sb.append("Загрузка ЦБ\n-----------\n");
        sb.append("Занято: ").append(formatDuration(centerBusy)).append(" из ")
                .append(formatDuration(horizonSeconds));
        if (horizonSeconds > 0) {
            sb.append(" (").append(String.format("%.1f", 100.0 * centerBusy / horizonSeconds)).append("%)");
        }
        sb.append('\n');
        sb.append("  выгрузка: ").append(formatDuration(centerUnloadBusySeconds)).append('\n');
        sb.append("  загрузка: ").append(formatDuration(centerLoadBusySeconds)).append("\n\n");

        long maxGapSeconds = 0;
        String maxGapPeriphery = "";
        for (PbSchedule pb : peripheries) {
            if (pb.exchanges > 1 && pb.maxGap > maxGapSeconds) {
                maxGapSeconds = pb.maxGap;
                maxGapPeriphery = pb.name();
            }
        }

        sb.append("Задержки и очередь\n------------------\n");
        sb.append("Максимальная задержка от планового срока («долг»): ")
                .append(formatDuration(maxDelaySeconds))
                .append(maxDelayPeriphery.isEmpty() ? "" : " (ПБ «" + maxDelayPeriphery + "»)")
                .append('\n');
        sb.append("Средняя задержка: ")
                .append(exchanges == 0 ? "—" : formatDuration(totalDelaySeconds / exchanges)).append('\n');
        sb.append("Максимальный интервал без успешного обмена: ")
                .append(maxGapSeconds == 0 ? "—" : formatDuration(maxGapSeconds))
                .append(maxGapPeriphery.isEmpty() ? "" : " (ПБ «" + maxGapPeriphery + "»)")
                .append('\n');
        sb.append("Максимальная длина очереди готовых ПБ: ").append(maxQueueLength).append("\n\n");

        sb.append("Проверки\n--------\n");
        sb.append("Сценарий «все ПБ доступны»: отказов, пауз ЦБ и заливок конфигурации не моделировалось.\n");
        if (now > horizonSeconds) {
            sb.append("Последний обмен завершился после горизонта на ")
                    .append(formatDuration(now - horizonSeconds))
                    .append(": операция начата до конца горизонта.\n");
        }
        sb.append("Повторный запуск с тем же seed даёт те же CSV-события и эту сводку.\n");
        return sb.toString();
    }

    /** ПБ, у которых интервал в карточке отличается от значения по умолчанию. */
    private String customIntervals() {
        long defaultSeconds = settings.getIntervalMinutes() * 60L;
        StringBuilder sb = new StringBuilder();
        for (PbSchedule pb : peripheries) {
            if (pb.intervalSeconds == defaultSeconds) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append("«").append(pb.name()).append("» — ")
                    .append(pb.intervalSeconds / 60).append(" мин");
        }
        return sb.toString();
    }

    private String peripheryList() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < peripheries.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(pbLabel(peripheries.get(i)));
        }
        return sb.toString();
    }

    private static String pbLabel(PbSchedule pb) {
        String sign = sign(pb.info);
        return "«" + pb.name() + "»" + (sign.isEmpty() ? "" : " (" + sign + ")");
    }

    private static String signPart(ServerInfo server) {
        String sign = sign(server);
        return sign.isEmpty() ? "" : " (код " + sign + ")";
    }

    private static String sign(ServerInfo server) {
        String value = server.getDbSign();
        return value == null ? "" : value.trim();
    }

    private static String composition(Batch batch) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < batch.pbs.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("«").append(batch.pbs.get(i).name()).append("»");
        }
        return sb.toString();
    }

    private static String signs(Batch batch) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < batch.pbs.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String sign = sign(batch.pbs.get(i).info);
            sb.append(sign.isEmpty() ? batch.pbs.get(i).name() : sign);
        }
        return sb.toString();
    }

    private static String centerUnloadFile(PbSchedule pb) {
        return "CP\\" + fileCode(pb) + "0.zip";
    }

    private static String peripheryUnloadFile(PbSchedule pb) {
        return "PC\\" + fileCode(pb) + "1.zip";
    }

    private static String fileCode(PbSchedule pb) {
        String sign = sign(pb.info);
        return sign.isEmpty() ? "PB" + pb.index : sign;
    }

    private String timeOf(long offsetSeconds) {
        return TIME_FORMAT.format(virtualStart.plusSeconds(offsetSeconds));
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }

    private static String formatDuration(long seconds) {
        long safe = Math.max(0, seconds);
        return String.format("%d:%02d:%02d", safe / 3600, (safe % 3600) / 60, safe % 60);
    }

    // ===== Вспомогательные типы =====

    /** Состояние одной периферийной базы в прогоне. */
    private static final class PbSchedule {
        private final ServerInfo info;
        private final int index;
        private long nextDue;
        private long intervalSeconds;
        private long lastDone;
        private boolean inBatch;
        private int exchanges;
        private long totalGap;
        private long maxGap;
        private long maxDelay;

        private PbSchedule(ServerInfo info, int index) {
            this.info = info;
            this.index = index;
        }

        private String name() {
            return normalize(info.getName());
        }
    }

    /** Накопленный батч периферийных баз. */
    private static final class Batch {
        private final long openAt;
        private long closeAt;
        private final List<PbSchedule> pbs = new ArrayList<>();

        private Batch(long openAt, long closeAt) {
            this.openAt = openAt;
            this.closeAt = closeAt;
        }
    }
}
