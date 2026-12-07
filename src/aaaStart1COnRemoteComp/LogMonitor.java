package aaaStart1COnRemoteComp;

import java.io.File;

/**
 * Мониторит лог-файлы на удалённых серверах и скачивает их.
 */
public class LogMonitor {

	private static final int DEFAULT_WAIT_SECONDS = 300;
	private static final int GUARDED_WAIT_SECONDS = 900;
	private static final int POLL_INTERVAL_MS = 1000;

	/**
	 * Результат мониторинга лога.
	 */
	public static class LogResult {
		private final File localFile;
		private final boolean success;
		private final String errorMessage;
		private final boolean stopRetrying;

		public LogResult(File localFile, boolean success, String errorMessage, boolean stopRetrying) {
			this.localFile = localFile;
			this.success = success;
			this.errorMessage = errorMessage;
			this.stopRetrying = stopRetrying;
		}

		public File getLocalFile() {
			return localFile;
		}

		public boolean isSuccess() {
			return success;
		}

		public String getErrorMessage() {
			return errorMessage;
		}

		public boolean shouldStopRetrying() {
			return stopRetrying;
		}
	}

	private static String extractFatalUploadError(String logContent) {
	    for (String line : logContent.split("\\R")) {
	        String[] fields = line.split(";", -1);

	        if (fields.length >= 8
	                && "DistUplErr".equals(fields[5].trim())
	                && "5".equals(fields[6].trim())) {

	            return fields[7].trim();
	        }
	    }

	    return null;
	}

	/**
	 * Извлекает текст ошибок 1С из строк лога: события DistUplErr, DistDnlErr,
	 * DistUplFail, DistDnldFail. Возвращает до трёх различных сообщений.
	 */
	private static String extractErrorText(String logContent) {
		java.util.LinkedHashSet<String> messages = new java.util.LinkedHashSet<>();
		for (String line : logContent.split("\\R")) {
			String[] fields = line.split(";", -1);
			if (fields.length < 8) {
				continue;
			}
			String event = fields[5].trim();
			if (!"DistUplErr".equals(event) && !"DistDnlErr".equals(event)
					&& !"DistUplFail".equals(event) && !"DistDnldFail".equals(event)) {
				continue;
			}
			StringBuilder text = new StringBuilder();
			for (int i = 7; i < fields.length; i++) {
				String part = fields[i].trim();
				if (part.isEmpty()) {
					continue;
				}
				if (text.length() > 0) {
					text.append("; ");
				}
				text.append(part);
			}
			if (text.length() > 0) {
				messages.add(text.toString());
			}
			if (messages.size() >= 3) {
				break;
			}
		}
		return messages.isEmpty() ? null : String.join(" | ", messages);
	}
	
	/**
	 * Ожидает завершения операции 1С по лог-файлу и скачивает его.
	 */
	public static LogResult waitAndDownload(SmbFileTransfer transfer, String remoteShare, String logFileName,
			int expectedOperations) {
		return waitAndDownload(transfer, remoteShare, logFileName, expectedOperations, null);
	}

	/**
	 * То же, но с наблюдением за процессом: если страж обнаружил зависание
	 * и завершил 1С, ожидание прекращается сразу.
	 */
	public static LogResult waitAndDownload(SmbFileTransfer transfer, String remoteShare, String logFileName,
			int expectedOperations, HangGuard guard) {
		long startTime = System.currentTimeMillis();
		AppLogger.info("Ожидаем завершения работы 1С по лог-файлу: " + logFileName + " (ожидаем операций: "
				+ expectedOperations + ")");

		// Размер "хвоста" для быстрой проверки (100 КБ)
		final int TAIL_SIZE_BYTES = 1024 * 100; 
		final int maxWaitSeconds = guard == null ? DEFAULT_WAIT_SECONDS : GUARDED_WAIT_SECONDS;

		while (true) {
			if (guard != null && guard.isAborted()) {
				return new LogResult(null, false, guard.getMessage(), true);
			}
			long elapsed = (System.currentTimeMillis() - startTime) / 1000;
			if (elapsed > maxWaitSeconds) {
				AppLogger.error("Таймаут ожидания завершения 1С (" + maxWaitSeconds + " сек).");
				return new LogResult(null, false, "Таймаут ожидания", false);
			}

			try {
				Thread.sleep(POLL_INTERVAL_MS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return new LogResult(null, false, "Прервано потоком", false);
			}

			try {
				if (!transfer.exists(remoteShare, logFileName)) {
					continue;
				}

				// ЧИТАЕМ ТОЛЬКО ХВОСТ ФАЙЛА
				String logTail = transfer.readFileTail(remoteShare, logFileName, TAIL_SIZE_BYTES, "windows-1251");

				// Считаем маркеры ТОЛЬКО в хвосте
				int successCount = countOccurrences(logTail, "DistUplSuc")
						+ countOccurrences(logTail, "DistDnldSuc");
				int failCount = countOccurrences(logTail, "DistDnldFail")
						+ countOccurrences(logTail, "DistUplFail") + countOccurrences(logTail, "DistDnlErr")
						+ countOccurrences(logTail, "DistUplErr");

				if (failCount > 0) {
				    // Если нашли ошибку, скачиваем лог целиком для анализа
				    AppLogger.info("В хвосте лога найден маркер ошибки. Скачиваем лог для анализа...");
				    File downloadedFile = downloadLog(transfer, remoteShare, logFileName);

				    if (downloadedFile != null) {
				        try {
				            AppLogger.error(LogTimeline.parse(downloadedFile,
				                    java.nio.charset.Charset.forName("windows-1251")).toString());
				        } catch (Exception e) {
				            AppLogger.error("Не удалось разобрать таймлайн лога: " + e.getMessage());
				        }
				    }
				    // Текст ошибки 1С — в журнал приложения, а не только «найдены маркеры»
				    String errorText = extractErrorText(logTail);
				    if (errorText != null) {
				        AppLogger.error("1С сообщает: " + errorText);
				    }
				    // Проверяем конкретную причину ошибки
				    String fatalError = extractFatalUploadError(logTail);
				    if (fatalError != null) {
				        AppLogger.error(fatalError);
				        return new LogResult(downloadedFile, false, fatalError, true);
				    }
				    return new LogResult(downloadedFile, false,
				            errorText == null ? "Найдены маркеры ошибок в логе" : errorText, false);
				}

				if (successCount >= expectedOperations) {
					AppLogger.milestone("В лог-файле найдено " + successCount + " маркеров успешного завершения. Всё готово.");
					break; // Выходим из цикла, чтобы скачать лог целиком
				}

			} catch (Exception e) {
				// Игнорируем временные ошибки
			}
		}

		// Скачиваем лог ОДИН РАЗ после успешного завершения
		File downloadedFile = downloadLog(transfer, remoteShare, logFileName);
		if (downloadedFile != null) {
		    long sizeInKb = downloadedFile.length() / 1024;
		    AppLogger.info("Лог-файл 1С скачан с сервера: " + downloadedFile.getAbsolutePath() + " (Размер: " + sizeInKb + " КБ)");
		    try {
		        LogTimeline lt = LogTimeline.parse(downloadedFile, java.nio.charset.Charset.forName("windows-1251"));
		        AppLogger.milestone(lt.toString());
		    } catch (Exception e) {
		        AppLogger.error("Не удалось разобрать таймлайн лога: " + e.getMessage());
		    }
		    return new LogResult(downloadedFile, true, null, false);
		} else {
		    return new LogResult(null, false, "Не удалось скачать лог", false);
		}
	}

	// Вспомогательный метод для скачивания лога
	private static File downloadLog(SmbFileTransfer transfer, String remoteShare, String logFileName) {
	    try {
	        File localDir = AppPaths.logs().toFile();
	        if (!localDir.exists()) localDir.mkdirs();
	        String localPath = localDir.getAbsolutePath() + File.separator + logFileName;
	        transfer.download(remoteShare, logFileName, localPath);
	        return new File(localPath);
	    } catch (Exception e) {
	        AppLogger.error("Не удалось скачать лог: " + e.getMessage());
	        return null;
	    }
	}

	/**
	 * Проверяет, появился ли лог-файл (без скачивания).
	 */
	public static boolean waitForLogCreation(SmbFileTransfer transfer, String remoteShare, String logFileName,
			int maxWaitSeconds) {
		return waitForLogCreation(transfer, remoteShare, logFileName, maxWaitSeconds, null);
	}

	/**
	 * То же, но с наблюдением за процессом: при обнаружении зависания ожидание
	 * прекращается.
	 */
	public static boolean waitForLogCreation(SmbFileTransfer transfer, String remoteShare, String logFileName,
			int maxWaitSeconds, HangGuard guard) {
		long startTime = System.currentTimeMillis();
		while ((System.currentTimeMillis() - startTime) / 1000 < maxWaitSeconds) {
			if (guard != null && guard.isAborted()) {
				return false;
			}
			try {
				Thread.sleep(1000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}

			try {
				if (transfer.exists(remoteShare, logFileName)) {
					return true;
				}
			} catch (Exception e) {
				// Если произошла ошибка сети или SMB, просто игнорируем её
				// и пробуем проверить файл еще раз в следующей итерации цикла
				// AppLogger.warn("Ожидание лога: " + e.getMessage());
			}
		}
		return false;
	}

	private static int countOccurrences(String text, String search) {
		int count = 0;
		int index = 0;
		while ((index = text.indexOf(search, index)) != -1) {
			count++;
			index += search.length();
		}
		return count;
	}
}
