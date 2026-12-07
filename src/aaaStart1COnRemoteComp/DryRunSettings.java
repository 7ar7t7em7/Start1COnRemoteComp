package aaaStart1COnRemoteComp;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;

/**
 * Параметры сухого прогона расписания обменов (режим simulate).
 *
 * Значения по умолчанию соответствуют первому прогону из
 * HANDOFF_schedule_dryrun.md (раздел 4) и разделу 10
 * NOTE_exchange_schedule_design.md: одна ЦБ, 11 ПБ, все базы доступны,
 * 24 часа виртуального времени, 1 час за 1 секунду.
 */
public class DryRunSettings {

    /** Центральная база первого прогона. */
    public static final String DEFAULT_CENTER_NAME = "Партнёр БУ";

    private String centerName = DEFAULT_CENTER_NAME;
    private int horizonMinutes = 24 * 60;
    private int acceleration = 3600;
    private long seed = 20261203L;
    private int intervalMinutes = 30;
    private int batchWindowMinutes = 5;
    private int maxBatchSize = 16;
    private int maxParallelPeripheryOperations = 4;

    private int centerUnloadSeconds = 15;
    private int peripheryLoadSeconds = 4;
    private int peripheryUnloadSeconds = 3;
    private int centerLoadPerPeripherySeconds = 3;
    private int configuratorLaunchSeconds = 5;

    private Path serversPath = ServerStorage.getFilePath();
    private Path outputDir = Paths.get("LogForDryTest");
    private LocalDateTime virtualStart = LocalDateTime.of(2026, 12, 3, 0, 0);
    private boolean staggeredStart = true;

    private DryRunSettings() {
    }

    /** Разбирает аргументы командной строки. Неизвестный параметр — ошибка. */
    public static DryRunSettings parse(String[] args) {
        DryRunSettings settings = new DryRunSettings();
        for (String arg : args) {
            settings.apply(arg);
        }
        settings.validate();
        return settings;
    }

    /** Краткая справка по параметрам (выводится в консоль). */
    public static String usage() {
        return """
                Сухой прогон расписания обменов (режим simulate).

                Запуск: java -cp "libs\\*;build-check" aaaStart1COnRemoteComp.DryRunSimulator [параметры]

                Параметры (все необязательные):
                  --center="Имя ЦБ"      центральная база (по умолчанию "Партнёр БУ")
                  --hours=24             горизонт в часах виртуального времени
                  --accel=3600           ускорение: секунд виртуального времени за секунду
                                         реального (0 — без пауз)
                  --seed=20261203        зерно сценария (для воспроизводимости)
                  --interval=30          интервал ПБ по умолчанию, если в карточке не задан
                  --batch=5              окно накопления батча в минутах (2–5 по проекту)
                  --parallel=4           максимум одновременных операций на ПБ
                  --start=2026-12-03T00:00  начало виртуального времени
                  --stagger=false        стартовать все ПБ одновременно, а не «лесенкой»
                  --servers=путь         файл конфигурации серверов (только чтение)
                  --out=путь             каталог результатов (по умолчанию LogForDryTest)
                  --help                 эта справка
                """;
    }

    private void apply(String arg) {
        int eq = arg.indexOf('=');
        String key = eq >= 0 ? arg.substring(0, eq) : arg;
        String value = eq >= 0 ? arg.substring(eq + 1) : "";

        switch (key) {
            case "--center" -> centerName = requireValue(key, value);
            case "--hours" -> horizonMinutes = 60 * parseInt(key, value, 1, 24 * 365);
            case "--accel" -> acceleration = parseInt(key, value, 0, 1_000_000);
            case "--seed" -> seed = parseLong(key, value);
            case "--interval" -> intervalMinutes = parseInt(key, value, 1, 24 * 60);
            case "--batch" -> batchWindowMinutes = parseInt(key, value, 0, 24 * 60);
            case "--parallel" -> maxParallelPeripheryOperations = parseInt(key, value, 1, 64);
            case "--start" -> virtualStart = parseDateTime(key, value);
            case "--stagger" -> staggeredStart = parseBoolean(key, value);
            case "--servers" -> serversPath = Paths.get(requireValue(key, value));
            case "--out" -> outputDir = Paths.get(requireValue(key, value));
            default -> throw new IllegalArgumentException("Неизвестный параметр: " + key);
        }
    }

    private void validate() {
        if (centerName.isBlank()) {
            throw new IllegalArgumentException("Не задано имя центральной базы");
        }
        if (batchWindowMinutes >= intervalMinutes) {
            throw new IllegalArgumentException("Окно батча (" + batchWindowMinutes
                    + " мин) должно быть меньше интервала обмена (" + intervalMinutes + " мин)");
        }
    }

    private static String requireValue(String key, String value) {
        if (value.isBlank()) {
            throw new IllegalArgumentException("Не задано значение параметра " + key);
        }
        return value.trim();
    }

    private static int parseInt(String key, String value, int min, int max) {
        int number;
        try {
            number = Integer.parseInt(requireValue(key, value));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Параметр " + key + " ожидает целое число: " + value);
        }
        if (number < min || number > max) {
            throw new IllegalArgumentException("Параметр " + key + " должен быть в диапазоне "
                    + min + ".." + max + ": " + value);
        }
        return number;
    }

    private static long parseLong(String key, String value) {
        try {
            return Long.parseLong(requireValue(key, value));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Параметр " + key + " ожидает целое число: " + value);
        }
    }

    private static boolean parseBoolean(String key, String value) {
        String text = requireValue(key, value);
        if ("true".equalsIgnoreCase(text) || "1".equals(text)) {
            return true;
        }
        if ("false".equalsIgnoreCase(text) || "0".equals(text)) {
            return false;
        }
        throw new IllegalArgumentException("Параметр " + key + " ожидает true или false: " + value);
    }

    private static LocalDateTime parseDateTime(String key, String value) {
        try {
            return LocalDateTime.parse(requireValue(key, value));
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Параметр " + key
                    + " ожидает дату и время вида 2026-12-03T00:00: " + value);
        }
    }

    public String getCenterName() { return centerName; }
    public int getHorizonMinutes() { return horizonMinutes; }
    public int getAcceleration() { return acceleration; }
    public long getSeed() { return seed; }
    public int getIntervalMinutes() { return intervalMinutes; }
    public int getBatchWindowMinutes() { return batchWindowMinutes; }
    public int getMaxBatchSize() { return maxBatchSize; }
    public int getMaxParallelPeripheryOperations() { return maxParallelPeripheryOperations; }
    public int getCenterUnloadSeconds() { return centerUnloadSeconds; }
    public int getPeripheryLoadSeconds() { return peripheryLoadSeconds; }
    public int getPeripheryUnloadSeconds() { return peripheryUnloadSeconds; }
    public int getCenterLoadPerPeripherySeconds() { return centerLoadPerPeripherySeconds; }
    public int getConfiguratorLaunchSeconds() { return configuratorLaunchSeconds; }
    public Path getServersPath() { return serversPath; }
    public Path getOutputDir() { return outputDir; }
    public LocalDateTime getVirtualStart() { return virtualStart; }
    public boolean isStaggeredStart() { return staggeredStart; }
}
