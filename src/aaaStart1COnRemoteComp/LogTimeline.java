package aaaStart1COnRemoteComp;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;

/** Временные метки, вычитанные из лог-файла 1С 7.7. */
public class LogTimeline {

    private String begAt = "";
    private String firstDataAt = "";
    private String lastDataAt = "";
    private String sucAt = "";
    private int statusCount = 0;
    private String lastObject = "";

    public String getBegAt()        { return begAt; }
    public String getFirstDataAt()  { return firstDataAt; }
    public String getLastDataAt()   { return lastDataAt; }
    public String getSucAt()        { return sucAt; }
    public int getStatusCount()     { return statusCount; }
    public String getLastObject()   { return lastObject; }

    /**
     * Разбирает лог 1С. Кодировка лога — windows-1251 (не Cp866!).
     * Формат строки: дата;время;пользователь;?;Distr;событие;код;статус;объект;текст;
     */
    public static LogTimeline parse(File log, Charset charset) {
        LogTimeline t = new LogTimeline();
        if (log == null || !log.isFile()) return t;

        try (var reader = Files.newBufferedReader(log.toPath(), charset)) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] f = line.split(";", -1);
                if (f.length < 6) continue;

                String at = f[1];          // HH:mm:ss из лога 1С
                switch (f[5]) {
                    case "DistUplBeg", "DistDnldBeg" -> t.begAt = at;
                    case "DistUplSuc", "DistDnldSuc" -> t.sucAt = at;
                    case "DistUplStatus", "DistDnldStatus" -> {
                        if (t.firstDataAt.isEmpty()) t.firstDataAt = at;
                        t.lastDataAt = at;
                        t.statusCount++;
                        // f[7] — слово-статус ("Новый"/"Изменен"), f[8] — идентификатор объекта
                        int objIdx = (f.length > 8) ? 8 : 7;
                        if (!f[objIdx].isBlank()) t.lastObject = f[objIdx];
                    }
                    default -> { }
                }
            }
        } catch (IOException e) {
            AppLogger.warn("Не удалось разобрать тайминг лога " + log.getName() + ": " + e.getMessage());
        }
        return t;
    }

    @Override
    public String toString() {
        if (begAt.isEmpty() && sucAt.isEmpty()) return "1С по логу: меток не найдено";
        return "1С по логу: старт " + nz(begAt)
                + " | первые данные " + nz(firstDataAt)
                + " | последние " + nz(lastDataAt)
                + " | финиш " + nz(sucAt)
                + " | изменений " + statusCount
                + (lastObject.isBlank() ? "" : " | последний объект " + lastObject);
    }

    private static String nz(String s) { return s == null || s.isBlank() ? "—" : s; }
}