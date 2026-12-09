package aaaStart1COnRemoteComp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Запускает команды на удалённом Windows-компьютере через WMI.
 *
 * Для обычных паролей сохраняется прежний запуск через WMIC.
 * Если пароль содержит символы, конфликтующие с разбором аргументов WMIC
 * или cmd.exe, используется PowerShell Get-WmiObject/Invoke-WmiMethod.
 * PowerShell запускается на локальном компьютере; удалённый сервер
 * продолжает получать запросы по WMI/DCOM (в том числе Windows Server 2003).
 */
public class WmiBatRunner {

    private final String host;
    private final String username;
    private final String password;
    private final long timeoutSeconds;

    public WmiBatRunner(String host, String username, String password, long timeoutSeconds) {
        this.host = host;
        this.username = username;
        this.password = password;
        this.timeoutSeconds = timeoutSeconds;
    }

    /** Запускает BAT-файл на удалённом компьютере. */
    public String runBat(String remoteBatPath) throws IOException, InterruptedException {
        return runCommand(remoteBatPath);
    }

    /**
     * Запускает произвольную команду на удалённом компьютере.
     * Например: "C:\\ae\\run.bat" или "cmd.exe /c mkdir C:\\ae\\Log".
     */
    public String runCommand(String command) throws IOException, InterruptedException {
        if (requiresPowerShell()) {
            return runCommandViaPowerShell(command);
        }

        List<String> cmdList = new ArrayList<>();
        cmdList.add("cmd.exe");
        cmdList.add("/c");
        cmdList.add("wmic");
        cmdList.add("/node:" + host);
        cmdList.add("/user:\"" + username + "\"");
        cmdList.add("/password:" + password);
        cmdList.add("process");
        cmdList.add("call");
        cmdList.add("create");
        cmdList.add(command);

        return executeAndRead(cmdList, timeoutSeconds,
                "Превышен таймаут запуска команды (" + timeoutSeconds + " сек)");
    }

    /**
     * Запятая разбирается WMIC как разделитель псевдонимов/аргументов.
     * Скобка может нарушить разбор команды оболочкой cmd.exe.
     * Для этих паролей используем WMI API из PowerShell, передавая пароль
     * через окружение процесса, а не в командной строке.
     */
    private boolean requiresPowerShell() {
        return password != null
                && (password.indexOf(',') >= 0
                || password.indexOf(';') >= 0
                || password.indexOf(')') >= 0);
    }

    private String runCommandViaPowerShell(String command) throws IOException, InterruptedException {
        String script =
                "$ErrorActionPreference = 'Stop'\n" +
                "$secure = ConvertTo-SecureString $env:WMI_PASSWORD -AsPlainText -Force\n" +
                "$credential = New-Object System.Management.Automation.PSCredential($env:WMI_USERNAME, $secure)\n" +
                "$result = Invoke-WmiMethod -ComputerName $env:WMI_HOST -Credential $credential " +
                "-Class Win32_Process -Name Create -ArgumentList $env:WMI_COMMAND -ErrorAction Stop\n" +
                "Write-Output ('ProcessId = ' + $result.ProcessId)\n" +
                "Write-Output ('ReturnValue = ' + $result.ReturnValue)\n";

        List<String> commandLine = powerShellCommand(script);
        ProcessBuilder builder = new ProcessBuilder(commandLine);
        Map<String, String> env = builder.environment();
        env.put("WMI_HOST", host);
        env.put("WMI_USERNAME", username);
        env.put("WMI_PASSWORD", password);
        env.put("WMI_COMMAND", command);

        return executeAndRead(builder, timeoutSeconds,
                "Превышен таймаут запуска команды (" + timeoutSeconds + " сек)");
    }

    private String runQueryViaPowerShell(String script, long timeout, String timeoutMessage)
            throws IOException, InterruptedException {
        List<String> commandLine = powerShellCommand(script);
        ProcessBuilder builder = new ProcessBuilder(commandLine);
        Map<String, String> env = builder.environment();
        env.put("WMI_HOST", host);
        env.put("WMI_USERNAME", username);
        env.put("WMI_PASSWORD", password);
        return executeAndRead(builder, timeout, timeoutMessage);
    }

    private List<String> powerShellCommand(String script) {
        String encodedScript = Base64.getEncoder().encodeToString(
                script.getBytes(StandardCharsets.UTF_16LE));

        List<String> commandLine = new ArrayList<>();
        commandLine.add("powershell.exe");
        commandLine.add("-NoLogo");
        commandLine.add("-NoProfile");
        commandLine.add("-NonInteractive");
        commandLine.add("-ExecutionPolicy");
        commandLine.add("Bypass");
        commandLine.add("-EncodedCommand");
        commandLine.add(encodedScript);
        return commandLine;
    }

    /**
     * Проверяет, запущен ли процесс на удалённом компьютере.
     * @param processName имя процесса (например, "1cv7s.exe")
     */
    public boolean isProcessRunning(String processName) throws IOException, InterruptedException {
        if (requiresPowerShell()) {
            String script =
                    "$ErrorActionPreference = 'Stop'\n" +
                    "$secure = ConvertTo-SecureString $env:WMI_PASSWORD -AsPlainText -Force\n" +
                    "$credential = New-Object System.Management.Automation.PSCredential($env:WMI_USERNAME, $secure)\n" +
                    "$filter = \"Name=\'\" + $env:WMI_PROCESS_NAME.Replace(\"\'\", \"\'\'\") + \"\'\"\n" +
                    "$items = Get-WmiObject -ComputerName $env:WMI_HOST -Credential $credential " +
                    "-Class Win32_Process -Filter $filter -ErrorAction Stop\n" +
                    "if ($items) { Write-Output ('ProcessId = ' + $items[0].ProcessId) } else { Write-Output 'ProcessId' }\n";
            List<String> commandLine = powerShellCommand(script);
            ProcessBuilder builder = new ProcessBuilder(commandLine);
            builder.environment().put("WMI_HOST", host);
            builder.environment().put("WMI_USERNAME", username);
            builder.environment().put("WMI_PASSWORD", password);
            builder.environment().put("WMI_PROCESS_NAME", processName);
            String output = executeAndRead(builder, timeoutSeconds,
                    "Превышен таймаут проверки процесса (" + timeoutSeconds + " сек)");
            return output.matches("(?s).*ProcessId\\s*=\\s*\\d+.*");
        }

        List<String> cmdList = new ArrayList<>();
        cmdList.add("cmd.exe");
        cmdList.add("/c");
        cmdList.add("wmic");
        cmdList.add("/node:" + host);
        cmdList.add("/user:\"" + username + "\"");
        cmdList.add("/password:" + password);
        cmdList.add("process");
        cmdList.add("where");
        cmdList.add("name='" + processName + "'");
        cmdList.add("get");
        cmdList.add("processid");

        String result = executeAndRead(cmdList, timeoutSeconds,
                "Превышен таймаут проверки процесса (" + timeoutSeconds + " сек)");
        return result.matches("(?s).*ProcessId\\s+\\d+.*");
    }

    public boolean isProcessAliveById(long pid) throws IOException, InterruptedException {
        if (requiresPowerShell()) {
            String script =
                    "$ErrorActionPreference = 'Stop'\n" +
                    "$secure = ConvertTo-SecureString $env:WMI_PASSWORD -AsPlainText -Force\n" +
                    "$credential = New-Object System.Management.Automation.PSCredential($env:WMI_USERNAME, $secure)\n" +
                    "$items = Get-WmiObject -ComputerName $env:WMI_HOST -Credential $credential " +
                    "-Class Win32_Process -Filter ('ProcessId=' + $env:WMI_PROCESS_ID) -ErrorAction Stop\n" +
                    "if ($items) { Write-Output ('ProcessId = ' + $items[0].ProcessId) } else { Write-Output 'ProcessId' }\n";
            List<String> commandLine = powerShellCommand(script);
            ProcessBuilder builder = new ProcessBuilder(commandLine);
            builder.environment().put("WMI_HOST", host);
            builder.environment().put("WMI_USERNAME", username);
            builder.environment().put("WMI_PASSWORD", password);
            builder.environment().put("WMI_PROCESS_ID", Long.toString(pid));
            String output = executeAndRead(builder, 10,
                    "Превышен таймаут проверки процесса (" + 10 + " сек)");
            return output.matches("(?s).*ProcessId\\s*=\\s*\\d+.*");
        }

        List<String> cmdList = new ArrayList<>();
        cmdList.add("cmd.exe");
        cmdList.add("/c");
        cmdList.add("wmic");
        cmdList.add("/node:" + host);
        cmdList.add("/user:\"" + username + "\"");
        cmdList.add("/password:" + password);
        cmdList.add("process");
        cmdList.add("where");
        cmdList.add("processid=" + pid);
        cmdList.add("get");
        cmdList.add("processid");

        String output = executeAndRead(cmdList, 10,
                "Превышен таймаут проверки процесса (10 сек)");
        return output.matches("(?s).*ProcessId\\s+\\d+.*");
    }

    /**
     * Описание процесса на удалённом компьютере.
     */
    public static final class ProcessEntry {
        public final long pid;
        public final String commandLine;

        public ProcessEntry(long pid, String commandLine) {
            this.pid = pid;
            this.commandLine = commandLine == null ? "" : commandLine;
        }
    }

    /** Список процессов с указанным именем образа и их командными строками. */
    public List<ProcessEntry> listProcesses(String processName) throws IOException, InterruptedException {
        if (requiresPowerShell()) {
            String script =
                    "$ErrorActionPreference = 'Stop'\n" +
                    "$secure = ConvertTo-SecureString $env:WMI_PASSWORD -AsPlainText -Force\n" +
                    "$credential = New-Object System.Management.Automation.PSCredential($env:WMI_USERNAME, $secure)\n" +
                    "$filter = \"Name='\" + $env:WMI_PROCESS_NAME.Replace(\"'\", \"''\") + \"'\"\n" +
                    "$items = Get-WmiObject -ComputerName $env:WMI_HOST -Credential $credential " +
                    "-Class Win32_Process -Filter $filter -ErrorAction Stop\n" +
                    "foreach ($p in $items) { Write-Output ('PID=' + $p.ProcessId); Write-Output ('CMD=' + $p.CommandLine); Write-Output 'END' }\n";
            List<String> commandLine = powerShellCommand(script);
            ProcessBuilder builder = new ProcessBuilder(commandLine);
            builder.environment().put("WMI_HOST", host);
            builder.environment().put("WMI_USERNAME", username);
            builder.environment().put("WMI_PASSWORD", password);
            builder.environment().put("WMI_PROCESS_NAME", processName);
            String output = executeAndRead(builder, timeoutSeconds,
                    "Превышен таймаут получения списка процессов (" + timeoutSeconds + " сек)");
            return parsePowerShellProcesses(output);
        }

        List<String> cmdList = new ArrayList<>();
        cmdList.add("cmd.exe");
        cmdList.add("/c");
        cmdList.add("wmic");
        cmdList.add("/node:" + host);
        cmdList.add("/user:\"" + username + "\"");
        cmdList.add("/password:" + password);
        cmdList.add("process");
        cmdList.add("where");
        cmdList.add("name='" + processName + "'");
        cmdList.add("get");
        cmdList.add("processid,commandline");
        cmdList.add("/format:list");

        String output = executeAndRead(cmdList, timeoutSeconds,
                "Превышен таймаут получения списка процессов (" + timeoutSeconds + " сек)");
        return parseWmicList(output);
    }

    /** Список дочерних процессов указанного PID. */
    public List<ProcessEntry> listProcessesByParent(long parentPid) throws IOException, InterruptedException {
        if (requiresPowerShell()) {
            String script =
                    "$ErrorActionPreference = 'Stop'\n" +
                    "$secure = ConvertTo-SecureString $env:WMI_PASSWORD -AsPlainText -Force\n" +
                    "$credential = New-Object System.Management.Automation.PSCredential($env:WMI_USERNAME, $secure)\n" +
                    "$items = Get-WmiObject -ComputerName $env:WMI_HOST -Credential $credential " +
                    "-Class Win32_Process -Filter ('ParentProcessId=' + $env:WMI_PARENT_PID) -ErrorAction Stop\n" +
                    "foreach ($p in $items) { Write-Output ('PID=' + $p.ProcessId); Write-Output ('CMD=' + $p.CommandLine); Write-Output 'END' }\n";
            List<String> commandLine = powerShellCommand(script);
            ProcessBuilder builder = new ProcessBuilder(commandLine);
            builder.environment().put("WMI_HOST", host);
            builder.environment().put("WMI_USERNAME", username);
            builder.environment().put("WMI_PASSWORD", password);
            builder.environment().put("WMI_PARENT_PID", Long.toString(parentPid));
            String output = executeAndRead(builder, timeoutSeconds,
                    "Превышен таймаут получения дочерних процессов (" + timeoutSeconds + " сек)");
            return parsePowerShellProcesses(output);
        }

        List<String> cmdList = new ArrayList<>();
        cmdList.add("cmd.exe");
        cmdList.add("/c");
        cmdList.add("wmic");
        cmdList.add("/node:" + host);
        cmdList.add("/user:\"" + username + "\"");
        cmdList.add("/password:" + password);
        cmdList.add("process");
        cmdList.add("where");
        cmdList.add("parentprocessid=" + parentPid);
        cmdList.add("get");
        cmdList.add("processid,commandline");
        cmdList.add("/format:list");

        String output = executeAndRead(cmdList, timeoutSeconds,
                "Превышен таймаут получения дочерних процессов (" + timeoutSeconds + " сек)");
        return parseWmicList(output);
    }

    /**
     * Суммарное процессорное время процесса в единицах 100 нс
     * (kernel + user). Возвращает -1, если процесс не найден.
     */
    public long getProcessCpu100ns(long pid) throws IOException, InterruptedException {
        if (requiresPowerShell()) {
            String script =
                    "$ErrorActionPreference = 'Stop'\n" +
                    "$secure = ConvertTo-SecureString $env:WMI_PASSWORD -AsPlainText -Force\n" +
                    "$credential = New-Object System.Management.Automation.PSCredential($env:WMI_USERNAME, $secure)\n" +
                    "$items = Get-WmiObject -ComputerName $env:WMI_HOST -Credential $credential " +
                    "-Class Win32_Process -Filter ('ProcessId=' + $env:WMI_PROCESS_ID) -ErrorAction Stop\n" +
                    "if ($items) { Write-Output ('CPU=' + ([int64]$items.KernelModeTime + [int64]$items.UserModeTime)) } else { Write-Output 'CPU=-1' }\n";
            List<String> commandLine = powerShellCommand(script);
            ProcessBuilder builder = new ProcessBuilder(commandLine);
            builder.environment().put("WMI_HOST", host);
            builder.environment().put("WMI_USERNAME", username);
            builder.environment().put("WMI_PASSWORD", password);
            builder.environment().put("WMI_PROCESS_ID", Long.toString(pid));
            String output = executeAndRead(builder, 20,
                    "Превышен таймаут получения CPU процесса (20 сек)");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("CPU=(-?\\d+)").matcher(output);
            return m.find() ? Long.parseLong(m.group(1)) : -1;
        }

        List<String> cmdList = new ArrayList<>();
        cmdList.add("cmd.exe");
        cmdList.add("/c");
        cmdList.add("wmic");
        cmdList.add("/node:" + host);
        cmdList.add("/user:\"" + username + "\"");
        cmdList.add("/password:" + password);
        cmdList.add("process");
        cmdList.add("where");
        cmdList.add("processid=" + pid);
        cmdList.add("get");
        cmdList.add("kernelmodetime,usermodetime");
        cmdList.add("/format:list");

        String output = executeAndRead(cmdList, 20,
                "Превышен таймаут получения CPU процесса (20 сек)");
        java.util.regex.Matcher kernel = java.util.regex.Pattern
                .compile("KernelModeTime=(\\d+)").matcher(output);
        java.util.regex.Matcher user = java.util.regex.Pattern
                .compile("UserModeTime=(\\d+)").matcher(output);
        if (!kernel.find() || !user.find()) {
            return -1;
        }
        return Long.parseLong(kernel.group(1)) + Long.parseLong(user.group(1));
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

    /** Текущие метрики процесса; null, если процесс не найден. */
    public ProcessMetrics getProcessMetrics(long pid) throws IOException, InterruptedException {
        String script =
                "$ErrorActionPreference = 'Stop'\n" +
                "$secure = ConvertTo-SecureString $env:WMI_PASSWORD -AsPlainText -Force\n" +
                "$credential = New-Object System.Management.Automation.PSCredential($env:WMI_USERNAME, $secure)\n" +
                "$p = Get-WmiObject -ComputerName $env:WMI_HOST -Credential $credential " +
                "-Class Win32_Process -Filter ('ProcessId=' + $env:WMI_PROCESS_ID) -ErrorAction Stop\n" +
                "if ($p) {\n" +
                "Write-Output ('PID=' + $p.ProcessId)\n" +
                "Write-Output ('CPU=' + ([int64]$p.KernelModeTime + [int64]$p.UserModeTime))\n" +
                "Write-Output ('WS=' + $p.WorkingSetSize)\n" +
                "Write-Output ('PF=' + $p.PageFileUsage)\n" +
                "Write-Output ('TH=' + $p.ThreadCount)\n" +
                "Write-Output ('HD=' + $p.HandleCount)\n" +
                "Write-Output ('RB=' + $p.ReadTransferCount)\n" +
                "Write-Output ('WB=' + $p.WriteTransferCount)\n" +
                "} else { Write-Output 'PID=-1' }\n";
        List<String> commandLine = powerShellCommand(script);
        ProcessBuilder builder = new ProcessBuilder(commandLine);
        builder.environment().put("WMI_HOST", host);
        builder.environment().put("WMI_USERNAME", username);
        builder.environment().put("WMI_PASSWORD", password);
        builder.environment().put("WMI_PROCESS_ID", Long.toString(pid));
        String output = executeAndRead(builder, 20,
                "Превышен таймаут получения состояния процесса (20 сек)");

        long parsedPid = parseLongValue(output, "PID");
        if (parsedPid <= 0) {
            return null;
        }
        return new ProcessMetrics(parsedPid,
                parseLongValue(output, "CPU"),
                parseLongValue(output, "WS"),
                parseLongValue(output, "PF"),
                (int) parseLongValue(output, "TH"),
                (int) parseLongValue(output, "HD"),
                parseLongValue(output, "RB"),
                parseLongValue(output, "WB"));
    }

    private static long parseLongValue(String output, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile(key + "=(-?\\d+)").matcher(output);
        return m.find() ? Long.parseLong(m.group(1)) : 0;
    }

    /** Завершает процесс по PID. Возвращает true, если завершение принято WMI. */
    public boolean terminateProcess(long pid) throws IOException, InterruptedException {
        if (requiresPowerShell()) {
            String script =
                    "$ErrorActionPreference = 'Stop'\n" +
                    "$secure = ConvertTo-SecureString $env:WMI_PASSWORD -AsPlainText -Force\n" +
                    "$credential = New-Object System.Management.Automation.PSCredential($env:WMI_USERNAME, $secure)\n" +
                    "$items = Get-WmiObject -ComputerName $env:WMI_HOST -Credential $credential " +
                    "-Class Win32_Process -Filter ('ProcessId=' + $env:WMI_PROCESS_ID) -ErrorAction Stop\n" +
                    "if ($items) { $r = $items.Terminate(); Write-Output ('RC=' + $r.ReturnValue) } else { Write-Output 'RC=0' }\n";
            List<String> commandLine = powerShellCommand(script);
            ProcessBuilder builder = new ProcessBuilder(commandLine);
            builder.environment().put("WMI_HOST", host);
            builder.environment().put("WMI_USERNAME", username);
            builder.environment().put("WMI_PASSWORD", password);
            builder.environment().put("WMI_PROCESS_ID", Long.toString(pid));
            String output = executeAndRead(builder, 20,
                    "Превышен таймаут завершения процесса (20 сек)");
            return output.contains("RC=0");
        }

        List<String> cmdList = new ArrayList<>();
        cmdList.add("cmd.exe");
        cmdList.add("/c");
        cmdList.add("wmic");
        cmdList.add("/node:" + host);
        cmdList.add("/user:\"" + username + "\"");
        cmdList.add("/password:" + password);
        cmdList.add("process");
        cmdList.add("where");
        cmdList.add("processid=" + pid);
        cmdList.add("call");
        cmdList.add("terminate");

        String output = executeAndRead(cmdList, 20,
                "Превышен таймаут завершения процесса (20 сек)");
        return output.contains("ReturnValue = 0") || output.toLowerCase().contains("successful");
    }

    private static List<ProcessEntry> parseWmicList(String output) {
        List<ProcessEntry> result = new ArrayList<>();
        String commandLine = "";
        long pid = -1;
        // wmic завершает строки последовательностью \r\r\n: при чтении построчно
        // между свойствами одной записи появляется пустая строка. Поэтому запись
        // закрываем только тогда, когда уже прочитан ProcessId, а пустые строки
        // до него игнорируем (иначе CommandLine теряется).
        String text = output.replace("\r\r\n", "\n")
                .replace("\r\n", "\n")
                .replace('\r', '\n');
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                if (pid > 0) {
                    result.add(new ProcessEntry(pid, commandLine));
                    commandLine = "";
                    pid = -1;
                }
                continue;
            }
            if (line.regionMatches(true, 0, "CommandLine=", 0, 12)) {
                commandLine = line.substring(12).trim();
            } else if (line.regionMatches(true, 0, "ProcessId=", 0, 10)) {
                try {
                    pid = Long.parseLong(line.substring(10).trim());
                } catch (NumberFormatException ignored) {
                    pid = -1;
                }
            }
        }
        if (pid > 0) {
            result.add(new ProcessEntry(pid, commandLine));
        }
        return result;
    }

    private static List<ProcessEntry> parsePowerShellProcesses(String output) {
        List<ProcessEntry> result = new ArrayList<>();
        long pid = -1;
        String commandLine = "";
        for (String raw : output.split("\\R")) {
            String line = raw.trim();
            if (line.startsWith("PID=")) {
                try {
                    pid = Long.parseLong(line.substring(4).trim());
                } catch (NumberFormatException ignored) {
                    pid = -1;
                }
            } else if (line.startsWith("CMD=")) {
                commandLine = line.substring(4).trim();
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

    private String executeAndRead(List<String> commandLine, long timeout, String timeoutMessage)
            throws IOException, InterruptedException {
        return executeAndRead(new ProcessBuilder(commandLine), timeout, timeoutMessage);
    }

    private String executeAndRead(ProcessBuilder builder, long timeout, String timeoutMessage)
            throws IOException, InterruptedException {
        builder.redirectErrorStream(true);
        Process process = builder.start();

        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), "Cp866"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append(System.lineSeparator());
            }
        }

        boolean finished = process.waitFor(timeout, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new IOException(timeoutMessage);
        }
        return output.toString();
    }
}
