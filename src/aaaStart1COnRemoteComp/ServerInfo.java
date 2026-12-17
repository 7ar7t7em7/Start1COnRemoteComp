package aaaStart1COnRemoteComp;

/**
 * Описывает удаленный сервер, на котором планируется запуск 1С 7.7.
 */
public class ServerInfo {
	
	private String id;
	private String parentName;
	
	/** Признак/код базы данных (DBSIGN из _1SDBSET) */
	private String dbSign;
	
	/** Краткое наименование сервера (отображается в списке) */
	private String name;

    /** Имя компьютера в сети (например, "SRV-1C-01") */
    private String computerName;

    /** IP-адрес сервера (например, "10.1.2.171") */
    private String ip;

    /** Полный путь к исполняемому файлу 1С 7.7 на сервере (например, "C:\\Program Files\\1cv77\\bin\\1cv77.exe") */
    private String program1CPath;

    /** Полный путь к каталогу базы данных 1С (например, "C:\\1C\\Base") */
    private String databasePath;

    /** Имя базы данных 1С (например, "Бухгалтерия") */
    private String databaseName;

    /** Признак: true — центральный сервер, false — периферийный */
    private boolean central;
    
    /** Логин для SMB и WMI (например, "svarog\\admin-db") */
    private String smbUser;

    /** Пароль для SMB и WMI */
    private String smbPassword;
    
    /** true = запуск через PsExec, false = запуск через WMI */
    private boolean usePsExec;
    
    private String shareName; // Имя сетевой шары (например, "1c_Rub")
    
    private String networkPath = "";

    /** Интервал автообмена в минутах; 0 — использовать значение по умолчанию. */
    private int intervalMinutes;

    /**
     * Максимальная длительность этапа загрузки в минутах; 0 — значение
     * по умолчанию. Применяется только к этапам «загрузка ПБ» и «загрузка ЦБ».
     */
    private int maxLoadMinutes;

    /**
     * Суффикс рабочего каталога/имён файлов обмена (5–10 символов).
     * Задаётся у центральной базы; ПБ используют суффикс родительской ЦБ.
     */
    private String exchangeSuffix;

    /** Значение интервала по умолчанию, если в карточке ПБ ничего не задано. */
    public static final int DEFAULT_INTERVAL_MINUTES = 30;

    /** Лимит загрузки по умолчанию и максимально допустимое значение, минут. */
    public static final int DEFAULT_MAX_LOAD_MINUTES = 5;
    public static final int MAX_LOAD_MINUTES_LIMIT = 11;

    // ===== Конструкторы =====

    /** Пустой конструктор (нужен для фреймворков и удобства) */
    public ServerInfo() {
    }

    public ServerInfo(String name, String computerName, String ip, String program1CPath,
            String databasePath, String databaseName, String dbSign, boolean central) {
this.name = name;
this.computerName = computerName;
this.ip = ip;
this.program1CPath = program1CPath;
this.databasePath = databasePath;
this.databaseName = databaseName;
this.dbSign = dbSign;
this.central = central;
ensureId();
}

    // ===== Геттеры и сеттеры =====

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public void ensureId() { if (id == null || id.isBlank()) id = java.util.UUID.randomUUID().toString(); }
    
    public String getSmbUser() { return smbUser; }
    public void setSmbUser(String smbUser) { this.smbUser = smbUser; }

    public String getSmbPassword() { return smbPassword; }
    public void setSmbPassword(String smbPassword) { this.smbPassword = smbPassword; }
    
    public String getParentName() { return parentName; }
    public void setParentName(String parentName) { this.parentName = parentName; }
    
    public String getDbSign() {
        return dbSign;
    }

    public void setDbSign(String dbSign) {
        this.dbSign = dbSign;
    }
    
    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getComputerName() {
        return computerName;
    }

    public void setComputerName(String computerName) {
        this.computerName = computerName;
    }

    public String getIp() {
        return ip;
    }

    public void setIp(String ip) {
        this.ip = ip;
    }

    public String getProgram1CPath() {
        return program1CPath;
    }

    public void setProgram1CPath(String program1CPath) {
        this.program1CPath = program1CPath;
    }

    public String getDatabasePath() {
        return databasePath;
    }

    public void setDatabasePath(String databasePath) {
        this.databasePath = databasePath;
    }

    public String getDatabaseName() {
        return databaseName;
    }

    public void setDatabaseName(String databaseName) {
        this.databaseName = databaseName;
    }

    public boolean isCentral() {
        return central;
    }

    public void setCentral(boolean central) {
        this.central = central;
    }
    
    public boolean isUsePsExec() { return usePsExec; }
    public void setUsePsExec(boolean usePsExec) { this.usePsExec = usePsExec; }
    
    public String getNetworkPath() {
        return networkPath == null ? "" : networkPath;
    }

    public void setNetworkPath(String networkPath) {
        this.networkPath = networkPath == null ? "" : networkPath;
    }

    /** Интервал автообмена в минутах; 0 — не задан (действует значение по умолчанию). */
    public int getIntervalMinutes() {
        return intervalMinutes;
    }

    public String getExchangeSuffix() {
        return exchangeSuffix;
    }

    public void setExchangeSuffix(String exchangeSuffix) {
        this.exchangeSuffix = exchangeSuffix == null ? null : exchangeSuffix.trim();
    }

    /** 5–10 символов: латиница, цифры, '_' и '-'. */
    public static boolean isValidExchangeSuffix(String value) {
        return value != null && value.trim().matches("[A-Za-z0-9_-]{5,10}");
    }

    public void setIntervalMinutes(int intervalMinutes) {
        this.intervalMinutes = intervalMinutes;
    }

    /** Интервал для планировщика: значение из карточки или 30 минут по умолчанию. */
    public int getEffectiveIntervalMinutes() {
        return intervalMinutes > 0 ? intervalMinutes : DEFAULT_INTERVAL_MINUTES;
    }

    /** Максимальная длительность этапа загрузки; 0 — не задана. */
    public int getMaxLoadMinutes() {
        return maxLoadMinutes;
    }

    public void setMaxLoadMinutes(int maxLoadMinutes) {
        this.maxLoadMinutes = maxLoadMinutes;
    }

    /** Лимит этапа загрузки: из карточки, иначе 5 минут; не больше 11. */
    public int getEffectiveMaxLoadMinutes() {
        if (maxLoadMinutes <= 0) {
            return DEFAULT_MAX_LOAD_MINUTES;
        }
        return Math.min(maxLoadMinutes, MAX_LOAD_MINUTES_LIMIT);
    }

    // ===== Удобные методы =====

    /** Возвращает "центр" или "периферия" — удобно для логов */
    public String getRole() {
        return central ? "центр" : "периферия";
    }

    /** Полный путь к базе: path + name */
    public String getFullDatabasePath() {
        if (databasePath == null || databaseName == null) {
            return null;
        }
        return databasePath + "\\" + databaseName;
    }

    @Override
    public String toString() {
        return "ServerInfo{" +
        		"parentName='" + parentName + '\'' +
                "name='" + name + '\'' +
                ", computerName='" + computerName + '\'' +
                ", ip='" + ip + '\'' +
                ", program1CPath='" + program1CPath + '\'' +
                ", databasePath='" + databasePath + '\'' +
                ", databaseName='" + databaseName + '\'' +
                ", dbSign='" + dbSign + '\'' +
                ", central=" + central +
                '}';
    }
    
    /**
     * Возвращает имя сетевой шары для папки базы.
     * Например: для "D:\Work_bases\Crimea_2026_Rub\" вернёт "Crimea_2026_Rub$"
     */
    public String getShareName() {
        // Если имя шары задано вручную — возвращаем его
        if (shareName != null && !shareName.isBlank()) {
            return shareName;
        }
        
        // Иначе вычисляем автоматически из пути к базе
        if (databasePath == null || databasePath.isBlank()) return null;
        String path = databasePath;
        while (path.endsWith("\\") || path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        int lastSlash = path.lastIndexOf("\\");
        if (lastSlash == -1) lastSlash = path.lastIndexOf("/");
        if (lastSlash == -1) return path + "$";
        
        String folderName = path.substring(lastSlash + 1);
        return folderName + "$";
    }
    
    public void setShareName(String shareName) {
        this.shareName = shareName;
    }
    
}
