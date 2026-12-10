package aaaStart1COnRemoteComp;

/**
 * Контекст записи журнала: база, операция, этап.
 *
 * <p>Передаётся в фоновые потоки явно, чтобы фильтр по базе и ID операции не
 * терял строки из {@code AutoExchangeManager} и {@code HangGuard}.
 */
public final class LogContext {

    private final String dbSign;
    private final String rootOpId;
    private final String fullOpId;
    private final String stage;

    public LogContext(String dbSign, String rootOpId, String fullOpId, String stage) {
        this.dbSign = dbSign;
        this.rootOpId = rootOpId;
        this.fullOpId = fullOpId;
        this.stage = stage;
    }

    public String getDbSign()  { return dbSign; }
    public String getRootOpId() { return rootOpId; }
    public String getFullOpId() { return fullOpId; }
    public String getStage()   { return stage; }
}
