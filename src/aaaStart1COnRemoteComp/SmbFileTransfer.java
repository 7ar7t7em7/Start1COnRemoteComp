package aaaStart1COnRemoteComp;

import jcifs.smb.NtlmPasswordAuthentication;
import jcifs.smb.SmbFile;
import jcifs.smb.SmbFileOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Класс для передачи файлов между локальным компьютером и удаленным Windows-сервером через SMB (JCIFS).
 * Работает с Windows Server 2003 (SMB 1.0/CIFS).
 */
public class SmbFileTransfer {

    private final NtlmPasswordAuthentication auth;
    private final String host;

    public SmbFileTransfer(String host, String username, String password) {
        this.host = host;
        this.auth = new NtlmPasswordAuthentication("", username, password);
    }

    /**
     * Загружает файл на удаленный сервер.
     *
     * @param localFilePath    Путь к файлу на локальном ПК (например, "C:\\local\\run_me.bat")
     * @param remoteSharePath  Путь к сетевой папке (например, "smb://10.1.2.171/C$/temp/")
     * @param remoteFileName   Имя файла на удаленной стороне (например, "run_me.bat")
     */
    public void upload(String localFilePath, String remoteSharePath, String remoteFileName) throws Exception {
        String remotePath = remoteSharePath + remoteFileName;
        SmbFile remoteFile = new SmbFile(remotePath, auth);

        try (FileInputStream localStream = new FileInputStream(localFilePath);
             SmbFileOutputStream remoteStream = new SmbFileOutputStream(remoteFile)) {

            byte[] buffer = new byte[8192];
            int bytesRead;
            while ((bytesRead = localStream.read(buffer)) != -1) {
                remoteStream.write(buffer, 0, bytesRead);
            }
        }
        AppLogger.info("Загружено: " + remotePath);
    }

    /**
     * Скачивает файл с удаленного сервера.
     *
     * @param remoteSharePath Путь к сетевой папке (например, "smb://10.1.2.171/C$/temp/")
     * @param remoteFileName  Имя файла на удаленной стороне (например, "result.txt")
     * @param localFilePath   Путь для сохранения на локальном ПК
     */
    public void download(String remoteSharePath, String remoteFileName, String localFilePath) throws Exception {
        String remotePath = remoteSharePath + remoteFileName;
        SmbFile remoteFile = new SmbFile(remotePath, auth);

        try (InputStream remoteStream = remoteFile.getInputStream();
             FileOutputStream localStream = new FileOutputStream(localFilePath)) {

            byte[] buffer = new byte[8192];
            int bytesRead;
            while ((bytesRead = remoteStream.read(buffer)) != -1) {
                localStream.write(buffer, 0, bytesRead);
            }
        }
        AppLogger.info("Скачано: " + localFilePath);
    }

    /**
     * Проверяет существование файла на удаленном сервере.
     */
    public boolean exists(String remoteSharePath, String remoteFileName) throws Exception {
        jcifs.smb.SmbFile dir = new jcifs.smb.SmbFile(remoteSharePath, auth);
        jcifs.smb.SmbFile[] files = dir.listFiles((jcifs.smb.SmbFileFilter) f -> 
            f.getName().equalsIgnoreCase(remoteFileName));
        return files.length > 0;
    }

    /**
     * Удаляет файл на удаленном сервере.
     */
    public void delete(String remoteSharePath, String remoteFileName) throws Exception {
        SmbFile remoteFile = new SmbFile(remoteSharePath + remoteFileName, auth);
        if (remoteFile.exists()) {
            remoteFile.delete();
        }
    }
    
    /**
     * Загружает байты в файл на удалённом сервере.
     */
    public void uploadBytes(byte[] data, String remoteSharePath, String remoteFileName) throws Exception {
        String remotePath = remoteSharePath + remoteFileName;
        jcifs.smb.SmbFile remoteFile = new jcifs.smb.SmbFile(remotePath, auth);

        try (jcifs.smb.SmbFileOutputStream out = new jcifs.smb.SmbFileOutputStream(remoteFile)) {
            out.write(data);
        }
        AppLogger.info("Загружено: " + remotePath + " (" + data.length + " байт)");
    }

    /**
     * Проверяет, существует ли папка на удалённом сервере.
     */
    public boolean folderExists(String remoteSharePath, String folderName) throws Exception {
        jcifs.smb.SmbFile dir = new jcifs.smb.SmbFile(remoteSharePath + folderName + "/", auth);
        return dir.exists() && dir.isDirectory();
    }
    
    /**
     * Создаёт папку на удалённом сервере, если её нет.
     *
     * @param remoteSharePath путь к шаре, например "smb://10.1.2.171/ae$/"
     * @param folderName      имя папки, например "Log"
     */
    public void mkdir(String remoteSharePath, String folderName) throws Exception {
        jcifs.smb.SmbFile dir = new jcifs.smb.SmbFile(remoteSharePath + folderName + "/", auth);
        if (!dir.exists()) {
            dir.mkdir();
            AppLogger.info("Создана папка: " + remoteSharePath + folderName);
        } 
    }
    
    /**
     * Возвращает размер файла на удалённом сервере в байтах.
     */
    public long getSize(String remoteSharePath, String remoteFileName) throws Exception {
        jcifs.smb.SmbFile file = new jcifs.smb.SmbFile(remoteSharePath + remoteFileName, auth);
        return file.length();
    }
    
    /**
     * Читает текстовый файл с удаленного сервера.
     */
    public String readFile(String remoteSharePath, String remoteFileName, String charsetName) throws Exception {
        jcifs.smb.SmbFile file = new jcifs.smb.SmbFile(remoteSharePath + remoteFileName, auth);
        try (java.io.InputStream is = file.getInputStream();
             java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            
            byte[] buffer = new byte[4096];
            int len;
            while ((len = is.read(buffer)) != -1) {
                baos.write(buffer, 0, len);
            }
            return baos.toString(charsetName); // Лог 1С в Cp866
        }
    }
    
    /**
     * Проверяет, доступна ли указанная шара на сервере.
     *
     * <p>Основная проверка — прямое подключение к шаре: она не требует прав на
     * перечисление всех шар (перечисление может быть запрещено политикой, тогда
     * как сама шара доступна). Если прямое подключение не удалось, резервно
     * перечисляем шары — старый способ. Ошибки пишутся в журнал приложения:
     * раньше они уходили только в stderr и при запуске через javaw пропадали.
     *
     * @param shareName имя шары (например, "ae$")
     * @return true, если шара существует и доступна, иначе false
     */
    public boolean shareExists(String shareName) {
        String sharePath = "smb://" + host + "/" + shareName + "/";
        Exception lastError = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                SmbFile share = new SmbFile(sharePath, auth);
                if (share.exists()) {
                    return true;
                }
            } catch (Exception e) {
                lastError = e;
                if (attempt == 1) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        if (lastError != null) {
            AppLogger.warn("Проверка шары '" + shareName + "' на " + host
                    + " прямым подключением не удалась: " + lastError.getMessage());
        }
        // Резерв: перечисление шар. Может не работать без прав администратора,
        // поэтому используется только после прямой проверки.
        try {
            SmbFile server = new SmbFile("smb://" + host + "/", auth);
            String[] shares = server.list();
            if (shares != null) {
                for (String share : shares) {
                    String cleanShare = share.endsWith("/") ? share.substring(0, share.length() - 1) : share;
                    if (cleanShare.equalsIgnoreCase(shareName)) {
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            AppLogger.warn("Перечисление шар на " + host + " не удалось: " + e.getMessage());
        }
        return false;
    }
    /**
     * Читает только конец файла (последние maxBytes байт).
     * Это позволяет быстро проверять маркеры в логах, не скачивая весь файл целиком.
     */
    /**
     * Читает только конец файла (последние maxBytes байт).
     * Это позволяет быстро проверять маркеры в логах, не скачивая весь файл целиком.
     */
    public String readFileTail(String remoteSharePath, String remoteFileName, int maxBytes, String charsetName) throws Exception {
        jcifs.smb.SmbFile file = new jcifs.smb.SmbFile(remoteSharePath + remoteFileName, auth);
        long fileSize = file.length();
        
        // Если файл маленький, читаем его целиком
        long startPos = Math.max(0, fileSize - maxBytes);
        int bytesToRead = (int) (fileSize - startPos);
        
        if (bytesToRead <= 0) return "";

        jcifs.smb.SmbRandomAccessFile raf = null;
        try {
            raf = new jcifs.smb.SmbRandomAccessFile(file, "r");
            raf.seek(startPos);
            byte[] buffer = new byte[bytesToRead];
            int totalRead = 0;
            while (totalRead < bytesToRead) {
                int read = raf.read(buffer, totalRead, bytesToRead - totalRead);
                if (read == -1) break;
                totalRead += read;
            }
            
            // Возвращаем прочитанный кусок в нужной кодировке
            return new String(buffer, 0, totalRead, charsetName);
            
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Exception e) {
                    // Игнорируем ошибку закрытия
                }
            }
        }
    }

}