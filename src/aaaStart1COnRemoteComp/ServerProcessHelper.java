package aaaStart1COnRemoteComp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Запросы к процессам 1С через локальный WMI на самом сервере.
 *
 * <p>На сервере лежит небольшой VBScript-помощник {@code ae_proc_helper.vbs}.
 * Его запускает PsExec, а сам помощник вызывает {@code cscript.exe}, который
 * обращается к локальному WMI. Удалённые WMI-подключения с ПК приложения не
 * используются. Помощник возвращает PID, командную строку, метрики процесса и
 * умеет завершать процесс по PID.
 */
public class ServerProcessHelper {

    private static final String HELPER_FILE = "ae_proc_helper.vbs";
    private static final String HELPER_REMOTE_PATH = "c:\\ae\\" + HELPER_FILE;
    private static final String PSEXEC_PATH = AppPaths.psexec().toString();
    private static final Charset OEM = Charset.forName("Cp866");
    private static final Set<String> UPLOADED_HOSTS = new HashSet<>();
    private static final Object UPLOAD_LOCK = new Object();

    private final String host;
    private final String username;
    private final String password;
    private final long timeoutSeconds;

    public ServerProcessHelper(String host, String username, String password, long timeoutSeconds) {
        this.host = host;
        this.username = username;
        this.password = password;
        this.timeoutSeconds = timeoutSeconds;
    }

    /**
     * Описание процесса на сервере.
     */
    public static final class ProcessEntry {
        public final long pid;
        public final String commandLine;

        public ProcessEntry(long pid, String commandLine) {
            this.pid = pid;
            this.commandLine = commandLine == null ? "" : commandLine;
        }
    }

    /** Снимок процесса для наблюдения за зависанием. */
    public static final class ProcessMetrics {
        public final long pid;
        public final long cpu100ns;
        public final long workingSet;
        public final long pageFileUsage;
        public final int threads;
        public final int handles;
        public final long readBytes;
        public final long writeBytes;

        public ProcessMetrics(long pid, long cpu100ns, long workingSet, long pageFileUsage,
                int threads, int handles, long readBytes, long writeBytes) {
            this.pid = pid;
            this.cpu100ns = cpu100ns;
            this.workingSet = workingSet;
            this.pageFileUsage = pageFileUsage;
            this.threads = threads;
            this.handles = handles;
            this.readBytes = readBytes;
            this.writeBytes = writeBytes;
        }
    }

    /** Список процессов с указанным именем образа и их командными строками. */
    public List<ProcessEntry> listProcesses(String processName)
            throws IOException, InterruptedException {
        String output = invoke("list", processName);
        return parseProcessEntries(output);
    }

    /** Список дочерних процессов указанного PID. */
    public List<ProcessEntry> listProcessesByParent(long parentPid)
            throws IOException, InterruptedException {
        String output = invoke("children", Long.toString(parentPid));
        return parseProcessEntries(output);
    }

    /** Проверяет, существует ли процесс с указанным PID. */
    public boolean isProcessAliveById(long pid) throws IOException, InterruptedException {
        String output = invoke("exists", Long.toString(pid));
        return "1".equals(values(output).get("FOUND"));
    }

    /** Текущие метрики процесса; null, если процесс не найден. */
    public ProcessMetrics getProcessMetrics(long pid) throws IOException, InterruptedException {
        String output = invoke("metrics", Long.toString(pid));
        Map<String, String> values = values(output);
        if (!"1".equals(values.get("FOUND"))) {
            return null;
        }
        long parsedPid = parseLong(values.get("PID"), -1);
        if (parsedPid <= 0) {
            return null;
        }
        long cpu = parseLong(values.get("KERNEL"), 0) + parseLong(values.get("USER"), 0);
        return new ProcessMetrics(parsedPid,
                cpu,
                parseLong(values.get("WS"), 0),
                parseLong(values.get("PF"), 0),
                (int) parseLong(values.get("TH"), 0),
                (int) parseLong(values.get("HD"), 0),
                parseLong(values.get("RB"), 0),
                parseLong(values.get("WB"), 0));
    }

    /** Завершает процесс по PID. Возвращает true, если локальный WMI принял завершение. */
    public boolean terminateProcess(long pid) throws IOException, InterruptedException {
        String output = invoke("terminate", Long.toString(pid));
        Map<String, String> values = values(output);
        return "1".equals(values.get("FOUND")) && "0".equals(values.get("RC"));
    }

    private String invoke(String action, String... args) throws IOException, InterruptedException {
        ensureHelperUploaded();

        StringBuilder remoteCommand = new StringBuilder();
        remoteCommand.append("cscript.exe //nologo ").append(HELPER_REMOTE_PATH)
                .append(' ').append(action);
        for (String arg : args) {
            remoteCommand.append(' ').append(arg);
        }

        List<String> cmdList = new ArrayList<>();
        cmdList.add(PSEXEC_PATH);
        cmdList.add("-accepteula");
        cmdList.add("-s");
        cmdList.add("\\\\" + host);
        cmdList.add("-u");
        cmdList.add(username);
        cmdList.add("-p");
        cmdList.add(password);
        cmdList.add("cmd.exe");
        cmdList.add("/c");
        cmdList.add(remoteCommand.toString());

        String output = runProcess(cmdList,
                "Превышен таймаут запроса к локальному WMI-помощнику на " + host
                        + " (" + timeoutSeconds + " сек)");
        String error = lineStartingWith(output, "ERROR=");
        if (error != null) {
            throw new IOException("Локальный WMI-помощник на " + host + ": "
                    + error.substring("ERROR=".length()));
        }
        if (lineStartingWith(output, "DONE") == null) {
            throw new IOException("Локальный WMI-помощник на " + host
                    + " не вернул результат: " + shortOutput(output));
        }
        return output;
    }

    /**
     * Загружает помощника в C:\ae на сервере. uploadBytes сам пишет в лог
     * «Загружено», поэтому повторно в пределах одного запуска приложения файл
     * не отправляется.
     */
    private void ensureHelperUploaded() throws IOException {
        String key = host.toLowerCase(Locale.ROOT);
        synchronized (UPLOAD_LOCK) {
            if (UPLOADED_HOSTS.contains(key)) {
                return;
            }
            byte[] data;
            try (InputStream in = ServerProcessHelper.class.getResourceAsStream(HELPER_FILE)) {
                if (in == null) {
                    throw new IOException("в classpath нет " + HELPER_FILE);
                }
                data = in.readAllBytes();
            }
            try {
                SmbFileTransfer smb = new SmbFileTransfer(host, username, password);
                smb.uploadBytes(data, "smb://" + host + "/ae$/", HELPER_FILE);
            } catch (Exception e) {
                throw new IOException("Не удалось загрузить " + HELPER_FILE + " на " + host
                        + ": " + e.getMessage(), e);
            }
            UPLOADED_HOSTS.add(key);
        }
    }

    private String runProcess(List<String> commandLine, String timeoutMessage)
            throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(commandLine);
        builder.redirectErrorStream(true);
        Process process = builder.start();

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        final IOException[] readError = new IOException[1];
        Thread reader = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                in.transferTo(output);
            } catch (IOException e) {
                readError[0] = e;
            }
        }, "ServerProcessHelper-reader");
        reader.setDaemon(true);
        reader.start();

        boolean finished;
        try {
            finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            throw e;
        }
        if (!finished) {
            process.destroyForcibly();
            reader.join(2000);
            throw new IOException(timeoutMessage);
        }
        reader.join(2000);
        if (readError[0] != null) {
            throw readError[0];
        }
        return new String(output.toByteArray(), OEM);
    }

    private static List<ProcessEntry> parseProcessEntries(String output) throws IOException {
        List<ProcessEntry> result = new ArrayList<>();
        long pid = -1;
        String commandLine = "";
        for (String raw : output.split("\\R")) {
            String line = raw.trim();
            if (line.startsWith("ERROR=")) {
                throw new IOException("Локальный WMI-помощник: "
                        + line.substring("ERROR=".length()));
            }
            if (line.startsWith("PID=")) {
                pid = parseLong(line.substring(4).trim(), -1);
                commandLine = "";
            } else if (line.startsWith("CMD=")) {
                commandLine = line.substring(4);
            } else if (line.equals("END")) {
                if (pid > 0) {
                    result.add(new ProcessEntry(pid, commandLine));
                }
                pid = -1;
                commandLine = "";
            }
        }
        return result;
    }

    private static Map<String, String> values(String output) {
        Map<String, String> result = new HashMap<>();
        for (String raw : output.split("\\R")) {
            String line = raw.trim();
            int eq = line.indexOf('=');
            if (eq > 0 && line.substring(0, eq).matches("[A-Z]+")) {
                result.put(line.substring(0, eq), line.substring(eq + 1).trim());
            }
        }
        return result;
    }

    private static long parseLong(String value, long fallback) {
        if (value == null || value.isEmpty()) {
            return fallback;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            try {
                return (long) Double.parseDouble(value);
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
    }

    private static String lineStartingWith(String output, String prefix) {
        for (String raw : output.split("\\R")) {
            String line = raw.trim();
            if (line.startsWith(prefix)) {
                return line;
            }
        }
        return null;
    }

    private static String shortOutput(String output) {
        String text = output == null ? "" : output.replace('\r', ' ').replace('\n', ' ').trim();
        return text.length() > 500 ? text.substring(text.length() - 500) : text;
    }
}
