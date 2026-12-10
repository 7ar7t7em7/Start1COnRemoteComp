# AGENTS.md — правила работы над проектом

## О проекте
- Java-приложение (JavaFX, десктоп) «Список серверов 1С».
- Проект Eclipse (Java Project, без Maven/Gradle), JDK 25.0.2, JavaFX SDK 25.0.2.
- Исходники: `src/aaaStart1COnRemoteComp`, библиотеки: `libs/`.
- Это рабочая копия для разработки. Другие копии/оригинальный репозиторий
  не изменять напрямую — изменения переносятся слиянием веток.

## Стартовая точка
- Текущее состояние работ и ближайшие задачи — `HANDOFF_current_state.md`.
  В начале сессии прочитать его и сверить с `git status` / `git log`; при
  расхождении сказать о нём, а не исправлять молча.
- После значимой работы обновить `HANDOFF_current_state.md` (дата, состояние,
  что сделано, что осталось).

## Ветки и коммиты
- Работаем в ветке `dev`. В `master` не коммитить.
- Новая задача — ветка от `dev`: `feature/<кратко>`, `fix/<кратко>`.
- Один коммит — одна логическая правка. Сообщения по-русски, в императиве:
  «Исправить ...», «Добавить ...».
- Перед коммитом: показать `git diff`, проверить сборку (см. ниже).
- Не коммитить `bin/`, `*.class` и временные файлы: они в `.gitignore`.
- `git push`, `merge`, `rebase`, `reset --hard`, `checkout --force`,
  `clean -fd` — только по явной команде пользователя.

## Сборка и проверка
Проверка компиляции вне Eclipse:
```
javac -encoding UTF-8 -cp "libs\*;C:\Program Files\Java\javafx-sdk-25.0.2\lib\*" -d build-check src\aaaStart1COnRemoteComp\*.java
```
- Исходники в UTF-8; русские строки в интерфейсе и логах сохранять.
- Ручное тестирование GUI выполняет пользователь; агент отвечает за сборку
  и проверку логики.

## Запуск в Eclipse
Основной способ — Main class `aaaStart1COnRemoteComp.MainApp` с VM-аргументами:
```
--module-path "C:\Program Files\Java\javafx-sdk-25.0.2\lib" --add-modules javafx.controls,javafx.fxml --enable-native-access=javafx.graphics
```
Готовая общая конфигурация лежит в корне проекта: `aaaStart1COnRemoteComp.launch`
(появляется в Run Configurations → Java Application после Refresh проекта).

Запасной способ без VM-аргументов — Main class `aaaStart1COnRemoteComp.Launcher`.
При нём JavaFX грузится из classpath, и JVM печатает предупреждения
про unnamed module и restricted native access; на работу это не влияет.

## Стиль
- Минимальные диффы: не переформатировать код вне задачи.
- Сохранять существующий стиль файла (отступы, именование).
- Комментарии и сообщения логов — по-русски, как в проекте.
- `.project` и `.classpath` не менять без необходимости.

## Документация
- Журнал проекта — `PROJECT_NOTES.md`; обновлять при значимых решениях.
- Тематические заметки — `NOTE_*.md`.