package aaaStart1COnRemoteComp;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Выполняет BAT-файлы на удалённых серверах через PsExec.
 */
public class RemoteExecutor {

    private static final String PSEXEC_PATH = AppPaths.psexec().toString();
    private static final int DEFAULT_TIMEOUT_SECONDS = 15 * 60;

    /**
     * Результат выполнения удалённой команды.
     */
    public static class ExecutionResult {
        private final int exitCode;
        private final String output;
        private long startedAt;
        private long finishedAt;

        public ExecutionResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }

        public String getShortString() {
            return "PsExec (ExitCode=" + exitCode + "): "
                    + output.trim().replace("\r\n", " ");
        }

        public long getStartedAt()  { return startedAt; }
        public long getFinishedAt() { return finishedAt; }
        public int  getExitCode()   { return exitCode; }

        public ExecutionResult withTimes(long startedAt, long finishedAt) {
            ExecutionResult r = new ExecutionResult(exitCode, output);
            r.startedAt = startedAt;
            r.finishedAt = finishedAt;
            return r;
        }

        public boolean isSuccess() {
            return exitCode == 0;
        }
    }

    /**
     * Запускает BAT-файл на удалённом сервере.
     */
    public static ExecutionResult execute(ServerInfo server, String remoteBatPath) throws Exception {
        long t0 = System.currentTimeMillis();
        ExecutionResult r = executeViaPsExec(server, remoteBatPath);
        return r.withTimes(t0, System.currentTimeMillis());
    }

    /**
     * PsExec: сначала как раньше — с {@code -i}, без {@code -h}. Если PsExec
     * не смог подключиться (ExitCode=6, «The handle is invalid» /
     * «Couldn't access»), повторяем с {@code -h} и без {@code -i}: на сервере
     * с UAC-фильтрацией нужен повышенный токен, а на сервере без
     * интерактивной сессии {@code -i} мешает. Проверено на Ялте 2026-12-10:
     * {@code -h} без {@code -i} подключается, без {@code -h} — нет.
     */
    private static ExecutionResult executeViaPsExec(ServerInfo server, String remoteBatPath)
            throws Exception {
        ExecutionResult result = runPsExec(server, remoteBatPath, true, false);
        if (result.isSuccess() || !isConnectError(result)) {
            return result;
        }
        AppLogger.warn("PsExec на " + server.getIp()
                + " не подключился, повторяем с -h без -i: " + result.getShortString());
        ExecutionResult retry = runPsExec(server, remoteBatPath, false, true);
        if (retry.isSuccess()) {
            AppLogger.info("PsExec на " + server.getIp() + " сработал с -h без -i.");
        }
        return retry;
    }

    /**
     * PsExec не смог подключиться к серверу (а не вернул код самого BAT):
     * ExitCode=6 и в выводе «Couldn't access» / «The handle is invalid».
     */
    private static boolean isConnectError(ExecutionResult result) {
        if (result.getExitCode() != 6 || result.output == null) {
            return false;
        }
        String text = result.output.toLowerCase(java.util.Locale.ROOT);
        return text.contains("couldn't access")
                || text.contains("handle is invalid")
                || text.contains("неверный дескриптор");
    }

    private static ExecutionResult runPsExec(ServerInfo server, String remoteBatPath,
            boolean interactive, boolean elevated) throws Exception {
        List<String> cmdList = new ArrayList<>();
        cmdList.add(PSEXEC_PATH);
        cmdList.add("-accepteula");
        if (elevated) {
            cmdList.add("-h");
        }
        if (interactive) {
            cmdList.add("-i");
        }
        cmdList.add("\\\\" + server.getIp());
        cmdList.add("-u");
        cmdList.add(server.getSmbUser());
        cmdList.add("-p");
        cmdList.add(server.getSmbPassword());
        cmdList.add(remoteBatPath);

        ProcessBuilder pb = new ProcessBuilder(cmdList);
        pb.redirectErrorStream(true);
        Process process = pb.start();

        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), "Cp866"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append(System.lineSeparator());
            }
        }

        boolean finished = process.waitFor(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            return new ExecutionResult(-1, "PsExec: Таймаут выполнения");
        }

        return new ExecutionResult(process.exitValue(), output.toString());
    }
}
