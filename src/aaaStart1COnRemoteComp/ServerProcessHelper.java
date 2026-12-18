package aaaStart1COnRemoteComp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
    /**
     * Скрипт помощника хранится прямо в классе: так он всегда доступен при
     * запуске из bin/Eclipse и не зависит от копирования ресурсов сборкой.
     */
    private static final String HELPER_SCRIPT = """
            Option Explicit

            ' Локальный помощник для наблюдения за процессами 1С на самом сервере.
            ' Запускается через cscript.exe (обычно на сервере его стартует PsExec).
            ' Использует только локальный WMI и печатает результат в виде строк key=value.
            '
            ' Команды:
            '   list <имя образа>   — PID и командная строка процессов;
            '   children <PID>      — дочерние процессы указанного PID;
            '   metrics <PID>       — CPU, память, потоки, дескрипторы и счётчики I/O;
            '   exists <PID>        — есть ли процесс с указанным PID;
            '   terminate <PID>     — завершить процесс.

            On Error Resume Next

            Dim action, svc, items, p, pidText, pid, count, q

            If WScript.Arguments.Count = 0 Then
                Fail "no action", 2
            End If
            action = LCase(WScript.Arguments(0))

            WScript.Echo "BEGIN"
            Set svc = GetObject("winmgmts:{impersonationLevel=impersonate}!\\\\.\\root\\cimv2")
            If Err.Number <> 0 Then
                Fail "WMI connect: " & Err.Number & " " & Err.Description, 2
            End If
            Err.Clear

            If action = "list" Then
                If WScript.Arguments.Count < 2 Then Fail "list: process name expected", 2
                q = "SELECT ProcessId, CommandLine FROM Win32_Process WHERE Name='" & _
                    EscapeWql(WScript.Arguments(1)) & "'"
                Set items = svc.ExecQuery(q)
                If Err.Number <> 0 Then Fail "list query: " & Err.Number & " " & Err.Description, 3
                count = 0
                For Each p In items
                    count = count + 1
                    WScript.Echo "PID=" & p.ProcessId
                    WScript.Echo "CMD=" & OneLine(p.CommandLine)
                    WScript.Echo "END"
                Next
                If Err.Number <> 0 Then Fail "list enumerate: " & Err.Number & " " & Err.Description, 3
                WScript.Echo "COUNT=" & count

            ElseIf action = "children" Then
                If WScript.Arguments.Count < 2 Then Fail "children: pid expected", 2
                pid = ParsePid(WScript.Arguments(1))
                q = "SELECT ProcessId, CommandLine FROM Win32_Process WHERE ParentProcessId=" & pid
                Set items = svc.ExecQuery(q)
                If Err.Number <> 0 Then Fail "children query: " & Err.Number & " " & Err.Description, 3
                count = 0
                For Each p In items
                    count = count + 1
                    WScript.Echo "PID=" & p.ProcessId
                    WScript.Echo "CMD=" & OneLine(p.CommandLine)
                    WScript.Echo "END"
                Next
                If Err.Number <> 0 Then Fail "children enumerate: " & Err.Number & " " & Err.Description, 3
                WScript.Echo "COUNT=" & count

            ElseIf action = "metrics" Then
                If WScript.Arguments.Count < 2 Then Fail "metrics: pid expected", 2
                pid = ParsePid(WScript.Arguments(1))
                q = "SELECT ProcessId, KernelModeTime, UserModeTime, WorkingSetSize, " & _
                    "PageFileUsage, ThreadCount, HandleCount, ReadTransferCount, " & _
                    "WriteTransferCount FROM Win32_Process WHERE ProcessId=" & pid
                Set items = svc.ExecQuery(q)
                If Err.Number <> 0 Then Fail "metrics query: " & Err.Number & " " & Err.Description, 3
                count = 0
                For Each p In items
                    count = count + 1
                    WScript.Echo "FOUND=1"
                    WScript.Echo "PID=" & p.ProcessId
                    WScript.Echo "KERNEL=" & Num(p.KernelModeTime)
                    WScript.Echo "USER=" & Num(p.UserModeTime)
                    WScript.Echo "WS=" & Num(p.WorkingSetSize)
                    WScript.Echo "PF=" & Num(p.PageFileUsage)
                    WScript.Echo "TH=" & Num(p.ThreadCount)
                    WScript.Echo "HD=" & Num(p.HandleCount)
                    WScript.Echo "RB=" & Num(p.ReadTransferCount)
                    WScript.Echo "WB=" & Num(p.WriteTransferCount)
                Next
                If Err.Number <> 0 Then Fail "metrics enumerate: " & Err.Number & " " & Err.Description, 3
                If count = 0 Then WScript.Echo "FOUND=0"

            ElseIf action = "exists" Then
                If WScript.Arguments.Count < 2 Then Fail "exists: pid expected", 2
                pid = ParsePid(WScript.Arguments(1))
                Set items = svc.ExecQuery("SELECT ProcessId FROM Win32_Process WHERE ProcessId=" & pid)
                If Err.Number <> 0 Then Fail "exists query: " & Err.Number & " " & Err.Description, 3
                count = 0
                For Each p In items
                    count = count + 1
                Next
                If Err.Number <> 0 Then Fail "exists enumerate: " & Err.Number & " " & Err.Description, 3
                If count > 0 Then
                    WScript.Echo "FOUND=1"
                Else
                    WScript.Echo "FOUND=0"
                End If

            ElseIf action = "terminate" Then
                If WScript.Arguments.Count < 2 Then Fail "terminate: pid expected", 2
                pid = ParsePid(WScript.Arguments(1))
                Set items = svc.ExecQuery("SELECT ProcessId FROM Win32_Process WHERE ProcessId=" & pid)
                If Err.Number <> 0 Then Fail "terminate query: " & Err.Number & " " & Err.Description, 3
                count = 0
                For Each p In items
                    count = count + 1
                    WScript.Echo "FOUND=1"
                    WScript.Echo "RC=" & p.Terminate()
                    If Err.Number <> 0 Then Fail "terminate call: " & Err.Number & " " & Err.Description, 3
                Next
                If Err.Number <> 0 Then Fail "terminate enumerate: " & Err.Number & " " & Err.Description, 3
                If count = 0 Then
                    WScript.Echo "FOUND=0"
                    WScript.Echo "RC=-1"
                End If

            Else
                Fail "unknown action: " & action, 2
            End If

            WScript.Echo "DONE"
            WScript.Quit 0

            Sub Fail(message, code)
                WScript.Echo "ERROR=" & message
                WScript.Quit code
            End Sub

            Function ParsePid(text)
                If Not IsNumeric(text) Then Fail "invalid pid: " & text, 2
                Err.Clear
                ParsePid = CLng(text)
                If Err.Number <> 0 Then Fail "invalid pid: " & text, 2
            End Function

            Function EscapeWql(text)
                EscapeWql = Replace(CStr(text), "'", "''")
            End Function

            Function SafeText(value)
                If IsNull(value) Or IsEmpty(value) Then
                    SafeText = ""
                Else
                    SafeText = CStr(value)
                End If
            End Function

            Function OneLine(value)
                Dim text
                text = SafeText(value)
                text = Replace(text, vbCrLf, " ")
                text = Replace(text, vbCr, " ")
                text = Replace(text, vbLf, " ")
                OneLine = text
            End Function

            Function Num(value)
                If IsNull(value) Or IsEmpty(value) Then
                    Num = 0
                ElseIf Not IsNumeric(value) Then
                    Num = 0
                Else
                    Num = CDbl(value)
                End If
            End Function
            """;

    private static final String PSEXEC_PATH = AppPaths.psexec().toString();
    private static final Charset OEM = Charset.forName("Cp866");
    private static final Set<String> UPLOADED_HOSTS = new HashSet<>();
    private static final Object UPLOAD_LOCK = new Object();
    private static final int MAX_HELPER_ATTEMPTS = 3;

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

        for (int attempt = 1; ; attempt++) {
            String requestId = UUID.randomUUID().toString().replace("-", "");
            String outputName = "ae_proc_helper_" + requestId + ".out";
            String outputRemotePath = "c:\\ae\\" + outputName;
            String helperService = "AEPH" + requestId.substring(0, 12);
            StringBuilder remoteCommand = new StringBuilder();
            remoteCommand.append("cscript.exe //nologo ").append(HELPER_REMOTE_PATH)
                    .append(' ').append(action);
            for (String arg : args) {
                remoteCommand.append(' ').append(arg);
            }
            // При запуске из Java PsExec вернул только BEGIN, без остальных
            // строк. Поэтому cscript пишет результат в отдельный файл на
            // сервере, который затем читается через уже доступную шару ae$.
            remoteCommand.append(" > ").append(outputRemotePath).append(" 2>&1");

            boolean interrupted = false;
            try {
                List<String> cmdList = new ArrayList<>();
                cmdList.add(PSEXEC_PATH);
                cmdList.add("-accepteula");
                cmdList.add("-s");
                // Своя служба PsExec на запрос: PSEXESVC уже занят запуском
                // BAT, параллельный запрос к той же службе периодически падал
                // с «Error reading public key length from PsExec services».
                cmdList.add("-r");
                cmdList.add(helperService);
                cmdList.add("\\\\" + host);
                cmdList.add("-u");
                cmdList.add(username);
                cmdList.add("-p");
                cmdList.add(password);
                cmdList.add("cmd.exe");
                cmdList.add("/c");
                cmdList.add(remoteCommand.toString());

                ProcessOutput psexec = runProcess(cmdList,
                        "Превышен таймаут запроса к локальному WMI-помощнику на " + host
                                + " (" + timeoutSeconds + " сек)");
                interrupted = psexec.interrupted;
                String output = readHelperOutput(outputName, psexec.output);
                String error = lineStartingWith(output, "ERROR=");
                if (error != null) {
                    throw new IOException("Локальный WMI-помощник на " + host + ": "
                            + error.substring("ERROR=".length()));
                }
                if (lineStartingWith(output, "DONE") == null) {
                    throw new RetryableHelperException("Локальный WMI-помощник на " + host
                            + " не вернул результат: " + shortOutput(output)
                            + "; PsExec: " + shortOutput(psexec.output));
                }
                return output;
            } catch (RetryableHelperException e) {
                if (interrupted || attempt >= MAX_HELPER_ATTEMPTS) {
                    throw e;
                }
                AppLogger.diagnostic("ServerProcessHelper: запрос " + action + " к " + host
                        + " не удался (" + e.getMessage() + "); повтор "
                        + (attempt + 1) + " из " + MAX_HELPER_ATTEMPTS);
                try {
                    Thread.sleep(500L * attempt);
                } catch (InterruptedException ie) {
                    interrupted = true;
                    throw ie;
                }
            } catch (InterruptedException e) {
                interrupted = true;
                throw e;
            } finally {
                deleteHelperOutput(outputName);
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private String readHelperOutput(String fileName, String psexecOutput)
            throws IOException, InterruptedException {
        IOException lastError = null;
        for (int attempt = 1; attempt <= 10; attempt++) {
            try {
                SmbFileTransfer smb = new SmbFileTransfer(host, username, password);
                String text = smb.readFile("smb://" + host + "/ae$/", fileName, OEM.name());
                if (text != null && !text.trim().isEmpty()) {
                    return text;
                }
                lastError = new IOException("файл результата пуст");
            } catch (Exception e) {
                lastError = new IOException(e.getMessage(), e);
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
        }
        throw new RetryableHelperException("Локальный WMI-помощник на " + host
                + " не вернул результат: не удалось прочитать " + fileName
                + (lastError == null ? "" : " (" + lastError.getMessage() + ")")
                + "; PsExec: " + shortOutput(psexecOutput), lastError);
    }

    private void deleteHelperOutput(String fileName) {
        try {
            SmbFileTransfer smb = new SmbFileTransfer(host, username, password);
            smb.delete("smb://" + host + "/ae$/", fileName);
        } catch (Exception e) {
            AppLogger.diagnostic("ServerProcessHelper: не удалось удалить " + fileName
                    + " на " + host + ": " + e.getMessage());
        }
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
            byte[] data = HELPER_SCRIPT
                    .replace("\n", "\r\n")
                    .getBytes(StandardCharsets.UTF_8);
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

    private ProcessOutput runProcess(List<String> commandLine, String timeoutMessage)
            throws IOException {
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

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        boolean finished = false;
        boolean interrupted = false;
        while (!finished) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            try {
                finished = process.waitFor(remaining, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                // Остановка сторожа не должна обрывать уже запущенный PsExec:
                // иначе на сервере остаётся незавершённая служба/запрос.
                interrupted = true;
            }
        }
        if (!finished) {
            process.destroyForcibly();
            try {
                reader.join(2000);
            } catch (InterruptedException e) {
                interrupted = true;
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            throw new IOException(timeoutMessage);
        }
        try {
            reader.join(2000);
        } catch (InterruptedException e) {
            interrupted = true;
        }
        if (readError[0] != null) {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            throw readError[0];
        }
        return new ProcessOutput(new String(output.toByteArray(), OEM), interrupted);
    }

    private static final class ProcessOutput {
        final String output;
        final boolean interrupted;

        ProcessOutput(String output, boolean interrupted) {
            this.output = output;
            this.interrupted = interrupted;
        }
    }

    private static final class RetryableHelperException extends IOException {
        RetryableHelperException(String message) {
            super(message);
        }

        RetryableHelperException(String message, Throwable cause) {
            super(message, cause);
        }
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
