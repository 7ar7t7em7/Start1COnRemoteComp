package aaaStart1COnRemoteComp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Базовые каталоги данных приложения (конфигурация, журналы, временные файлы,
 * PsExec).
 *
 * <p>По умолчанию используется {@code D:\ae}. Порядок выбора:
 * <ol>
 *   <li>системное свойство {@code -Dae.home=...};</li>
 *   <li>переменная окружения {@code AE_HOME};</li>
 *   <li>{@code D:\ae}, если диск {@code D:} существует;</li>
 *   <li>{@code C:\ae}, если диска {@code D:} нет.</li>
 * </ol>
 *
 * <p>Так приложение можно перенести на компьютер без диска D: — достаточно
 * скопировать туда каталог {@code ae} (или указать свой путь параметром).
 * Путь на удалённых серверах ({@code c:\ae}) этим не затрагивается.
 */
public final class AppPaths {

    public static final String SYSTEM_PROPERTY = "ae.home";
    public static final String ENV_VARIABLE = "AE_HOME";

    private static final Path BASE = resolveBase();

    private AppPaths() {
    }

    public static Path base() {
        return BASE;
    }

    public static Path config() {
        return BASE.resolve("Config");
    }

    public static Path logs() {
        return BASE.resolve("Logs");
    }

    public static Path temp() {
        return BASE.resolve("Temp");
    }

    public static Path utils() {
        return BASE.resolve("Utils");
    }

    public static Path psexec() {
        return utils().resolve("PSTools").resolve("PsExec.exe");
    }

    private static Path resolveBase() {
        String property = System.getProperty(SYSTEM_PROPERTY);
        if (property != null && !property.isBlank()) {
            return Paths.get(property.trim()).toAbsolutePath();
        }
        String environment = System.getenv(ENV_VARIABLE);
        if (environment != null && !environment.isBlank()) {
            return Paths.get(environment.trim()).toAbsolutePath();
        }
        if (Files.exists(Paths.get("D:\\"))) {
            return Paths.get("D:\\ae").toAbsolutePath();
        }
        return Paths.get("C:\\ae").toAbsolutePath();
    }
}
