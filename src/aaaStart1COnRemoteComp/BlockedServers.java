package aaaStart1COnRemoteComp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Список периферийных баз, заблокированных после зависания 1С.
 *
 * <p>Блокировка снимается только вручную: пункт «Снять блокировку» в контекстном
 * меню ПБ. Хранится в {@code D:\ae\Config\blocked.json} как карта
 * {@code serverId -> причина}.
 */
public final class BlockedServers {

    private static final Path FILE = Paths.get("D:\\ae\\Config\\blocked.json");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type TYPE = new TypeToken<Map<String, String>>() {}.getType();
    private static final Map<String, String> BLOCKED = new LinkedHashMap<>();

    static {
        load();
    }

    private BlockedServers() {
    }

    private static synchronized void load() {
        if (!Files.isRegularFile(FILE)) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(FILE, StandardCharsets.UTF_8)) {
            Map<String, String> loaded = GSON.fromJson(reader, TYPE);
            BLOCKED.clear();
            if (loaded != null) {
                BLOCKED.putAll(loaded);
            }
        } catch (Exception e) {
            AppLogger.warn("Не удалось прочитать " + FILE + ": " + e.getMessage());
        }
    }

    private static synchronized void save() {
        try {
            Files.createDirectories(FILE.getParent());
            try (Writer writer = Files.newBufferedWriter(FILE, StandardCharsets.UTF_8)) {
                GSON.toJson(BLOCKED, writer);
            }
        } catch (Exception e) {
            AppLogger.warn("Не удалось сохранить " + FILE + ": " + e.getMessage());
        }
    }

    public static synchronized boolean isBlocked(ServerInfo server) {
        return server != null && server.getId() != null && BLOCKED.containsKey(server.getId());
    }

    public static synchronized String reason(ServerInfo server) {
        if (server == null || server.getId() == null) {
            return null;
        }
        return BLOCKED.get(server.getId());
    }

    public static synchronized void block(ServerInfo server, String reason) {
        if (server == null || server.isCentral()) {
            return;
        }
        server.ensureId();
        BLOCKED.put(server.getId(), reason == null ? "заблокирована" : reason);
        save();
    }

    public static synchronized void unblock(ServerInfo server) {
        if (server == null || server.getId() == null) {
            return;
        }
        if (BLOCKED.remove(server.getId()) != null) {
            save();
            AppLogger.milestone("БЛОКИРОВКА СНЯТА: ПБ «" + server.getName() + "»");
        }
    }
}
