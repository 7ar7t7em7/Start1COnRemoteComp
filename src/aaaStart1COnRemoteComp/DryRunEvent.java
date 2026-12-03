package aaaStart1COnRemoteComp;

/**
 * Одно событие сухого прогона.
 *
 * @param offsetSeconds смещение от начала виртуального времени
 * @param kind          код события (например, CENTER_UNLOAD_START)
 * @param center        имя центральной базы (может быть пустым)
 * @param periphery     имя периферийной базы (может быть пустым)
 * @param detail        подробности для журнала и CSV
 */
public record DryRunEvent(long offsetSeconds, String kind, String center, String periphery, String detail) {
}
