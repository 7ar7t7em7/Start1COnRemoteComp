package aaaStart1COnRemoteComp;

import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.concurrent.Task;
import javafx.fxml.FXML;
import javafx.geometry.Pos;
import javafx.geometry.Insets;
import javafx.scene.control.*;
import javafx.scene.control.SelectionMode;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.stage.Stage;

import java.io.IOException;
import java.io.File;
import java.awt.Desktop;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

public class MainController {

	@FXML
	private TreeTableView<ServerInfo> treeTableView;

	@FXML
	private TreeTableColumn<ServerInfo, String> colName;
	@FXML
	private TreeTableColumn<ServerInfo, String> colLast;
	@FXML
	private TreeTableColumn<ServerInfo, String> colAuto;
	@FXML
	private TreeTableColumn<ServerInfo, String> colState;

    @FXML
    private Button readDbButton;

    @FXML
    private TableView<LogEntry> logArea;

    @FXML
    private TableColumn<LogEntry, String> colLogTime;
    @FXML
    private TableColumn<LogEntry, String> colLogDb;
    @FXML
    private TableColumn<LogEntry, String> colLogOp;
    @FXML
    private TableColumn<LogEntry, String> colLogMessage;

    @FXML
    private ComboBox<String> logDbFilter;

    private FilteredList<LogEntry> logFiltered;
    /** Автопрокрутка журнала включена по умолчанию; переключается в меню таблицы. */
    private boolean autoScrollEnabled = true;
    /** Пока открыто контекстное меню дерева, не перерисовываем строки. */
    private boolean treeContextMenuOpen;

    private final ObservableList<ServerInfo> servers = FXCollections.observableArrayList();
    private AutoExchangeManager autoExchange;


    @FXML
    private void initialize() {
        // Мягкое выделение строк дерева (вместо насыщенного синего Modena).
        treeTableView.setStyle("-fx-selection-bar: #68d6f7;"
                + " -fx-selection-bar-non-focused: #68d6f7;"
                + " -fx-selection-bar-text: #000000;");
        // Таблица журнала: колонки, фильтры, контекстное меню
        setupLogTable();
        AppLogger.service("Каталог данных приложения: " + AppPaths.base());

        // Настройка ячейки для лога (множественное выделение)
        logArea.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);

        // Создаем контекстное меню для списка логов
        ContextMenu logContextMenu = new ContextMenu();

        // Пункт 1: Копировать одну строку
        MenuItem copySingleItem = new MenuItem("Копировать строку");
        copySingleItem.setOnAction(e -> {
            LogEntry selected = logArea.getSelectionModel().getSelectedItem();
            if (selected != null) {
                copyToClipboard(selected.getDisplayLine());
            }
        });

        // Пункт 2: Копировать всё выделенное
        MenuItem copySelectedItem = new MenuItem("Копировать выделенное");
        copySelectedItem.setOnAction(e -> {
            List<LogEntry> selectedItems = logArea.getSelectionModel().getSelectedItems();
            if (!selectedItems.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (LogEntry entry : selectedItems) {
                    sb.append(entry.getDisplayLine()).append("\n");
                }
                copyToClipboard(sb.toString().trim());
            }
        });
        // Пункт 3: Копировать весь лог
        MenuItem copyAllItem = new MenuItem("Копировать весь лог");
        copyAllItem.setOnAction(e -> {
            if (!logArea.getItems().isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (LogEntry entry : logArea.getItems()) {
                    sb.append(entry.getDisplayLine()).append("\n");
                }
                copyToClipboard(sb.toString().trim());
            }
        });

        logContextMenu.getItems().addAll(copySingleItem, copySelectedItem, copyAllItem);
        CheckMenuItem autoScrollItem = new CheckMenuItem("Автоскролл");
        autoScrollItem.setSelected(autoScrollEnabled);
        autoScrollItem.selectedProperty().addListener(
                (obs, oldVal, newVal) -> autoScrollEnabled = newVal);
        logContextMenu.getItems().addAll(new SeparatorMenuItem(), autoScrollItem);
        logArea.setContextMenu(logContextMenu);

        AppLogger.info("Приложение запущено.");

        // Колонка «Автообмен»: обратный отсчёт перерисовываем раз в 5 секунд.
        javafx.animation.Timeline autoColTimer = new javafx.animation.Timeline(
                new javafx.animation.KeyFrame(javafx.util.Duration.seconds(5),
                        e -> refreshTreeSafely()));
        autoColTimer.setCycleCount(javafx.animation.Animation.INDEFINITE);
        autoColTimer.play();
        ExchangeStateStore.setChangeListener(() ->
                javafx.application.Platform.runLater(this::refreshTreeSafely));

        jcifs.Config.setProperty("jcifs.smb.client.attrExpirationPeriod", "0");

        // ==== Корневой узел (невидимый) ====
        TreeItem<ServerInfo> root = new TreeItem<>(null);
        root.setExpanded(true);
        treeTableView.setRoot(root);
        treeTableView.setShowRoot(false);

        // ==== Колонки: фабрики значений ====
        colName.setCellValueFactory(p -> {
            ServerInfo s = p.getValue().getValue();
            String display = "";
            if (s != null) {
                display = s.getName();
                if (display == null || display.isBlank()) {
                    display = s.getComputerName() != null ? s.getComputerName() : "(без имени)";
                }
            }
            return new javafx.beans.property.SimpleStringProperty(display);
        });

        colLast.setCellValueFactory(p -> {
            ServerInfo s = p.getValue().getValue();
            return new javafx.beans.property.SimpleStringProperty(s == null ? "" : getLastInfo(s));
        });

        colLast.setCellFactory(_ -> new TreeTableCell<ServerInfo, String>() {
            @Override
            protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setText(null);
                } else {
                    setText(item);
                }
                setAlignment(javafx.geometry.Pos.CENTER);
            }
        });
        colLast.setStyle("-fx-alignment: CENTER;");

        if (colAuto == null) {
            // Совместимость со старым MainLayout.fxml: колонки ещё нет в FXML.
            colAuto = new TreeTableColumn<>("Автообмен");
            colAuto.setPrefWidth(220);
            int stateIndex = treeTableView.getColumns().indexOf(colState);
            treeTableView.getColumns().add(stateIndex < 0
                    ? treeTableView.getColumns().size() : stateIndex, colAuto);
            AppLogger.warn("В MainLayout.fxml нет колонки colAuto — создана программно; "
                    + "обновите FXML на этом компьютере.");
        }

        colAuto.setCellValueFactory(p -> {
            ServerInfo s = p.getValue().getValue();
            return new javafx.beans.property.SimpleStringProperty(autoExchangeText(s));
        });
        colAuto.setCellFactory(_ -> new TreeTableCell<ServerInfo, String>() {
            @Override
            protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null || item.isBlank() ? null : item);
                setAlignment(javafx.geometry.Pos.CENTER);
            }
        });
        colAuto.setStyle("-fx-alignment: CENTER;");

        colState.setCellValueFactory(p -> {
            ServerInfo server = p.getValue().getValue();
            return new javafx.beans.property.SimpleStringProperty(formatExchangeState(server));
        });
        colState.setCellFactory(_ -> new TreeTableCell<ServerInfo, String>() {
            {
                ContextMenu clearMenu = new ContextMenu();
                MenuItem clearItem = new MenuItem("Очистить");
                clearItem.setOnAction(e -> {
                    ServerInfo server = getTreeTableRow() == null
                            ? null : getTreeTableRow().getItem();
                    if (server == null || server.isCentral()) return;
                    boolean wasRunning = ExchangeService.isExchangeActive(server);
                    boolean stateCleared = ExchangeStateStore.clear(server);
                    if (!wasRunning && (stateCleared || !ExchangeService.isExchangeActive(server))) {
                        ServerInfo central = findCentralFor(server);
                        if (central != null) {
                            ExchangeService.clearExchangeTemp(central, server);
                        }
                    }
                    refreshTreeSafely();
                });
                clearMenu.getItems().add(clearItem);
                clearMenu.setOnShowing(e -> treeContextMenuOpen = true);
                clearMenu.setOnHidden(e -> {
                    treeContextMenuOpen = false;
                    refreshTreeSafely();
                });
                setContextMenu(clearMenu);
            }

            @Override
            protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                ServerInfo server = getTreeTableRow() == null ? null : getTreeTableRow().getItem();
                ExchangeState state = server == null ? null : ExchangeStateStore.get(server);
                boolean blocked = server != null && !server.isCentral() && BlockedServers.isBlocked(server);

                String text = item;
                if (blocked) {
                    text = "⚠ " + (item == null || item.isBlank() ? "требует внимания" : item);
                }
                if (empty || text == null || text.isBlank()) {
                    setText(null);
                    setTooltip(null);
                    setStyle("");
                } else {
                    setText(text);
                    if (blocked) {
                        setTooltip(new Tooltip("Заблокирована: " + BlockedServers.reason(server)));
                        setStyle("-fx-text-fill: #c62828; -fx-padding: 2 5 2 5;");
                    } else {
                        setTooltip(state == null ? null : new Tooltip(buildStateTooltip(state)));
                        String color = "#555555";
                        if (state != null) {
                            if (state.getStatus() == ExchangeStatus.SUCCESS) color = "#16803c";
                            else if (state.getStatus() == ExchangeStatus.FAILED || state.getStatus() == ExchangeStatus.INTERRUPTED) color = "#c62828";
                            else if (state.getStatus() == ExchangeStatus.RUNNING) color = "#b7791f";
                        }
                        setStyle("-fx-text-fill: " + color + "; -fx-padding: 2 5 2 5;");
                    }
                }
            }
        });

        // ==== Кнопка обновления в заголовке "Последний обмен" ====
        Button refreshBtn = new Button("⟳");
        refreshBtn.setStyle("-fx-padding: 0 6 0 6; -fx-font-size: 11px; -fx-cursor: hand;");
        refreshBtn.setOnAction(e -> treeTableView.refresh());

        javafx.scene.layout.HBox headerBox = new javafx.scene.layout.HBox(6);
        headerBox.setAlignment(javafx.geometry.Pos.CENTER);
        headerBox.getChildren().addAll(new javafx.scene.control.Label("Последний обмен"), refreshBtn);

        colLast.setGraphic(headerBox);
        colLast.setText(null); // текст теперь внутри графики

        // ==== Цвет текста в колонке "Имя" ====
        colName.setCellFactory(_ -> new TreeTableCell<ServerInfo, String>() {
            @Override
            protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);

                // Фиксируем внутренние отступы ячейки, чтобы текст не менял
                // положение при переходе строки в состояние выделения.
                setPadding(new Insets(2, 5, 2, 5));

                ServerInfo server = (getTreeTableRow() != null) ? getTreeTableRow().getItem() : null;

                if (empty || item == null || server == null) {
                    setText(null);
                    setStyle("");
                } else {
                    setText(item);
                    if (isFullyFilled(server)) {
                        setStyle("-fx-text-fill: green;");
                    } else {
                        setStyle("-fx-text-fill: red;");
                    }
                }
            }
        });

        // ==== Строка: контекстное меню и двойной клик ====
        treeTableView.setRowFactory(tv -> {
            TreeTableRow<ServerInfo> row = new TreeTableRow<>();

            // Пункты обмена для центральной строки (старое меню ЦБ).
            MenuItem unloadItem = new MenuItem();
            unloadItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s != null && s.isCentral()) onUnloadData(s);
            });

            MenuItem loadItem = new MenuItem();
            loadItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s != null && s.isCentral()) onLoadToPeriphery(s);
            });

            // Для ПБ все действия обмена собраны в два подменю.
            Menu centerMenu = new Menu("Центр");
            MenuItem unloadForPeripheryItem = new MenuItem();
            unloadForPeripheryItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s == null || s.isCentral()) return;
                runPeripheralExchange(s, "Выгрузка данных для периферии",
                        central -> ExchangeService.unloadCenterDataForPeriphery(s, central));
            });
            MenuItem sendToPeripheryItem = new MenuItem();
            sendToPeripheryItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s == null || s.isCentral()) return;
                runPeripheralExchange(s, "Отправка файла на периферию",
                        central -> ExchangeService.sendCenterFileToPeriphery(s, central));
            });
            MenuItem loadToPeripheryItem = new MenuItem();
            loadToPeripheryItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s == null || s.isCentral()) return;
                runPeripheralExchange(s, "Загрузка данных в периферию",
                        central -> ExchangeService.loadToPeripheryOnly(s, central));
            });
            MenuItem exchangeCenterToPeripheryItem = new MenuItem();
            exchangeCenterToPeripheryItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s == null || s.isCentral()) return;
                runPeripheralExchange(s, "Выгрузка из Центра и загрузка в ПБ",
                        central -> ExchangeService.exchangeCenterToPeriphery(s, central));
            });
            centerMenu.getItems().addAll(unloadForPeripheryItem, sendToPeripheryItem,
                    loadToPeripheryItem, new SeparatorMenuItem(),
                    exchangeCenterToPeripheryItem);

            Menu peripheryMenu = new Menu("Периферия");
            MenuItem unloadForCenterItem = new MenuItem();
            unloadForCenterItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s == null || s.isCentral()) return;
                runPeripheralExchange(s, "Выгрузка данных из периферии",
                        central -> ExchangeService.unloadFromPeripheryOnly(s, central));
            });
            MenuItem sendToCenterItem = new MenuItem();
            sendToCenterItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s == null || s.isCentral()) return;
                runPeripheralExchange(s, "Отправка файла в Центр",
                        central -> ExchangeService.sendPeripheryFileToCenter(s, central));
            });
            MenuItem loadToCenterItem = new MenuItem();
            loadToCenterItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s == null || s.isCentral()) return;
                runPeripheralExchange(s, "Загрузка данных в Центр",
                        central -> ExchangeService.loadToCenterOnly(central, s));
            });
            MenuItem exchangePeripheryToCenterItem = new MenuItem();
            exchangePeripheryToCenterItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s == null || s.isCentral()) return;
                runPeripheralExchange(s, "Выгрузка из ПБ и загрузка в Центр",
                        central -> ExchangeService.exchangePeripheryToCenter(s, central));
            });
            peripheryMenu.getItems().addAll(unloadForCenterItem, sendToCenterItem,
                    loadToCenterItem, new SeparatorMenuItem(), exchangePeripheryToCenterItem);
            
            // Автообмен для выбранной периферийной базы (галочка)
            CheckMenuItem autoExchangeItem = new CheckMenuItem("Автообмен");
            autoExchangeItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s == null || s.isCentral() || autoExchange == null) return;
                autoExchange.setEnabled(s, autoExchangeItem.isSelected());
                refreshTreeSafely();
            });

            // Ручная остановка всех действий с одной ПБ
            MenuItem stopItem = new MenuItem("Стоп");
            stopItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s != null) onStopPeripheral(s);
            });

            // Полная остановка операций центральной базы
            MenuItem stopAutoExchangeItem = new MenuItem("Остановить все операции ЦБ");
            stopAutoExchangeItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s != null) onStopCentral(s);
            });

            // Снятие блокировки после зависания 1С (только вручную)
            MenuItem unblockItem = new MenuItem("Снять блокировку");
            unblockItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s == null || s.isCentral()) return;
                BlockedServers.unblock(s);
                refreshTreeSafely();
            });

            MenuItem editItem = new MenuItem("Редактировать");
            editItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s != null) editServer(s);
            });

            MenuItem pingItem = new MenuItem("Проверка доступности");
            pingItem.setOnAction(e -> {
                ServerInfo s = row.getItem();
                if (s != null) onPingServer(s);
            });

            ContextMenu menu = new ContextMenu(autoExchangeItem, unloadItem, loadItem, centerMenu,
                    peripheryMenu, stopItem, stopAutoExchangeItem, unblockItem,
                    new SeparatorMenuItem(), pingItem, editItem);
            row.setContextMenu(menu);

            // Перед показом меню освежаем галочку и видимость пунктов:
            // состояние могло измениться из другой строки или планировщиком.
            menu.setOnShowing(e -> {
                treeContextMenuOpen = true;
                ServerInfo current = row.getItem();
                boolean periphery = current != null && !current.isCentral();
                unloadItem.setVisible(!periphery);
                loadItem.setVisible(!periphery);
                centerMenu.setVisible(periphery);
                peripheryMenu.setVisible(periphery);
                if (periphery) updatePeripheralExchangeMenuTexts(current,
                        unloadForPeripheryItem, sendToPeripheryItem, loadToPeripheryItem,
                        exchangeCenterToPeripheryItem, unloadForCenterItem, sendToCenterItem,
                        loadToCenterItem, exchangePeripheryToCenterItem);
                autoExchangeItem.setVisible(periphery);
                autoExchangeItem.setSelected(periphery
                        && autoExchange != null && autoExchange.isEnabled(current));
                stopItem.setVisible(periphery);
                stopAutoExchangeItem.setVisible(current != null && current.isCentral());
                unblockItem.setVisible(periphery && BlockedServers.isBlocked(current));
            });
            menu.setOnHidden(e -> {
                treeContextMenuOpen = false;
                refreshTreeSafely();
            });

            // Строки переиспользуются, поэтому подпись пункта обмена
            // обновляем при смене элемента в строке
            row.itemProperty().addListener((_, _, s) -> {
                if (s == null) {
                    row.setContextMenu(null);
                } else {
                    unloadItem.setText("Выгрузить из центра");
                    loadItem.setText("Загрузить в периферию");
                    unloadItem.setVisible(s.isCentral());
                    loadItem.setVisible(s.isCentral());
                    centerMenu.setVisible(!s.isCentral());
                    peripheryMenu.setVisible(!s.isCentral());
                    if (!s.isCentral()) {
                        updatePeripheralExchangeMenuTexts(s, unloadForPeripheryItem,
                                sendToPeripheryItem, loadToPeripheryItem,
                                exchangeCenterToPeripheryItem, unloadForCenterItem,
                                sendToCenterItem, loadToCenterItem,
                                exchangePeripheryToCenterItem);
                    }

                    // "Автообмен" и "Стоп" — только для периферии
                    autoExchangeItem.setVisible(!s.isCentral());
                    autoExchangeItem.setSelected(!s.isCentral()
                            && autoExchange != null && autoExchange.isEnabled(s));
                    stopItem.setVisible(!s.isCentral());

                    // Остановить операции можно с центральной строки
                    stopAutoExchangeItem.setVisible(s.isCentral());
                    
                    row.setContextMenu(menu);
                }
            });

            // Двойной клик — открываем диалог только для чтения
            row.addEventFilter(MouseEvent.MOUSE_PRESSED, event -> {
                if (event.getButton() == MouseButton.PRIMARY && event.getClickCount() == 2) {
                    event.consume();
                    ServerInfo selected = row.getItem();
                    if (selected != null) {
                        openDialog(selected, true);
                    }
                }
            });

            return row;
        });

        // ==== Слушаем изменение выделения ====
        treeTableView.getSelectionModel().selectedItemProperty().addListener(
                (_, _, newVal) -> {
                    ServerInfo s = (newVal == null) ? null : newVal.getValue();
                    updateReadDbButtonState(s);
                });
        readDbButton.setDisable(true);

        // ==== Загружаем данные ====
        try {
            servers.addAll(ServerStorage.load());
            autoExchange = new AutoExchangeManager(
                    () -> javafx.application.Platform.runLater(this::refreshTreeSafely));
            autoExchange.updateServers(servers);
            rebuildTree();
            autoExchange.start();
        } catch (IOException e) {
            showWarning("Не удалось загрузить список серверов:\n" + e.getMessage());
        }
    }

    /** Перерисовывает дерево, но не трогает строки, пока открыто контекстное меню. */
    private void refreshTreeSafely() {
        if (!treeContextMenuOpen) {
            treeTableView.refresh();
        }
    }


    // ============================================================
    //  ЖУРНАЛ: ТАБЛИЦА И ФИЛЬТРЫ
    // ============================================================

    private void setupLogTable() {
        colLogTime.setCellValueFactory(p -> new ReadOnlyStringWrapper(p.getValue().getTimeText()));
        colLogDb.setCellValueFactory(p -> new ReadOnlyStringWrapper(
                p.getValue().getDbSign() == null ? "" : p.getValue().getDbSign()));
        colLogOp.setCellValueFactory(p -> new ReadOnlyStringWrapper(
                p.getValue().getFullOpId() == null ? "" : p.getValue().getFullOpId()));
        colLogMessage.setCellValueFactory(p -> new ReadOnlyStringWrapper(
                p.getValue().getText() == null ? "" : p.getValue().getText()));

        // Цвет строки по уровню
        logArea.setRowFactory(tv -> new TableRow<>() {
            @Override
            protected void updateItem(LogEntry item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setStyle("");
                } else if (item.getLevel() == AppLogger.Level.ERROR) {
                    setStyle("-fx-text-fill: red;");
                } else if (item.getLevel() == AppLogger.Level.WARN) {
                    setStyle("-fx-text-fill: #b35c00;");
                } else {
                    setStyle("");
                }
            }
        });

        // Детали — в подсказке, в таблице только короткая строка
        colLogMessage.setCellFactory(col -> new TableCell<>() {
            @Override
            protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty ? null : item);
                LogEntry entry = getTableRow() == null ? null : getTableRow().getItem();
                if (entry != null && entry.getDetails() != null && !entry.getDetails().isBlank()) {
                    Tooltip tip = new Tooltip(entry.getDetails());
                    tip.setWrapText(true);
                    tip.setMaxWidth(600);
                    setTooltip(tip);
                } else {
                    setTooltip(null);
                }
            }
        });

        logArea.setPlaceholder(new Label("Нет сообщений"));

        logFiltered = new FilteredList<>(AppLogger.getUiLogData(), e -> true);
        logArea.setItems(logFiltered);

        // Автопрокрутка к последней строке при добавлении записи.
        AppLogger.getUiLogData().addListener((ListChangeListener<LogEntry>) change -> {
            if (!autoScrollEnabled || logArea.getItems().isEmpty()) return;
            javafx.application.Platform.runLater(
                    () -> logArea.scrollTo(logArea.getItems().size() - 1));
        });

        refreshLogDbFilter();
        if (logDbFilter != null) {
            logDbFilter.valueProperty().addListener((obs, oldVal, val) -> applyLogFilter());
        }
        applyLogFilter();
    }

    /** Заполняет выпадающий список баз (dbSign) без дублей. */
    private void refreshLogDbFilter() {
        if (logDbFilter == null) return;
        String current = logDbFilter.getValue();
        List<String> signs = new ArrayList<>();
        for (ServerInfo s : servers) {
            if (notBlank(s.getDbSign())) {
                String sign = s.getDbSign().trim();
                if (!signs.contains(sign)) signs.add(sign);
            }
        }
        signs.sort(String.CASE_INSENSITIVE_ORDER);
        logDbFilter.getItems().setAll("Все базы");
        logDbFilter.getItems().addAll(signs);
        logDbFilter.setValue(current != null && logDbFilter.getItems().contains(current)
                ? current : "Все базы");
    }

    /** Фильтр окна: виды ОПЕРАЦИЯ/РЕЗУЛЬТАТ/ПРОБЛЕМА (+ WARN/ERROR) и выбранная база. */
    private void applyLogFilter() {
        if (logFiltered == null) return;

        String db = logDbFilter == null ? null : logDbFilter.getValue();
        boolean allDbs = db == null || db.equals("Все базы");

        logFiltered.setPredicate(entry -> {
            if (!entry.getCategory().isVisibleInUi()
                    && entry.getLevel() == AppLogger.Level.INFO) {
                return false;
            }
            if (!allDbs) {
                String sign = entry.getDbSign() == null ? "" : entry.getDbSign().trim();
                if (!sign.equalsIgnoreCase(db)) return false;
            }
            return true;
        });
    }

    /** Открывает текущий файл журнала приложения. */
    @FXML
    private void onOpenLog() {
        File file = AppLogger.currentLogFile();
        if (!file.isFile()) {
            showWarning("Файл журнала ещё не создан:\n" + file.getAbsolutePath());
            return;
        }
        try {
            if (!Desktop.isDesktopSupported()) {
                showWarning("Открытие файлов не поддерживается в этой системе.\nЖурнал: "
                        + file.getAbsolutePath());
                return;
            }
            Desktop.getDesktop().open(file);
        } catch (Exception e) {
            showWarning("Не удалось открыть журнал:\n" + e.getMessage()
                    + "\nФайл: " + file.getAbsolutePath());
        }
    }


    // ============================================================
    //  РАБОТА С ДЕРЕВОМ
    // ============================================================

    private List<String> getPossibleParentNames(ServerInfo exclude) {
        List<String> result = new ArrayList<>();
        for (ServerInfo s : servers) {
            if (s.isCentral() && s != exclude && notBlank(s.getName())) {
                result.add(s.getName());
            }
        }
        return result;
    }

    private void rebuildTree() {
        TreeItem<ServerInfo> root = treeTableView.getRoot();
        root.getChildren().clear();

        for (ServerInfo s : servers) {
            if (s.getParentName() == null || s.getParentName().isBlank()) {
                TreeItem<ServerInfo> item = new TreeItem<>(s);
                item.setExpanded(true);
                root.getChildren().add(item);
            }
        }

        for (ServerInfo s : servers) {
            String parent = s.getParentName();
            if (parent == null || parent.isBlank()) continue;

            TreeItem<ServerInfo> parentItem = findTreeItem(root, parent);
            if (parentItem != null) {
                TreeItem<ServerInfo> child = new TreeItem<>(s);
                parentItem.getChildren().add(child);
            } else {
                TreeItem<ServerInfo> orphan = new TreeItem<>(s);
                root.getChildren().add(orphan);
            }
        }

        if (autoExchange != null) {
            autoExchange.updateServers(new ArrayList<>(servers));
        }
        refreshLogDbFilter();
    }

    private TreeItem<ServerInfo> findTreeItem(TreeItem<ServerInfo> node, String parentName) {
        for (TreeItem<ServerInfo> child : node.getChildren()) {
            ServerInfo s = child.getValue();
            if (s != null && parentName.equals(s.getName())) {
                return child;
            }
            TreeItem<ServerInfo> found = findTreeItem(child, parentName);
            if (found != null) return found;
        }
        return null;
    }

    private ServerInfo getSelectedServer() {
        TreeItem<ServerInfo> item = treeTableView.getSelectionModel().getSelectedItem();
        return item == null ? null : item.getValue();
    }

    private void updateReadDbButtonState(ServerInfo selected) {
        boolean enabled = (selected != null) && selected.isCentral();
        readDbButton.setDisable(!enabled);
    }

    // ============================================================
    //  КНОПКИ
    // ============================================================

    @FXML
    private void onAdd() {
        ServerInfo newServer = new ServerInfo();
        ServerEditDialog dialog = new ServerEditDialog(getStage(), newServer, false, getPossibleParentNames(newServer));
        dialog.showAndWait();
        if (dialog.isOkClicked()) {
            if (dialog.isCentralSelected()
                    && !isExchangeSuffixUnique(null, dialog.getExchangeSuffix())) {
                showWarning("Суффикс обмена уже используется другой центральной базой.");
                return;
            }
            dialog.applyToServer(newServer);
            servers.add(newServer);
            rebuildTree();
            saveServers();
        }
    }

    @FXML
    private void onEdit() {
        ServerInfo selected = getSelectedServer();
        if (selected == null) {
            showWarning("Выберите сервер для редактирования.");
            return;
        }
        editServer(selected);
    }

    private void editServer(ServerInfo server) {
        if (server == null) return;

        ServerEditDialog dialog = new ServerEditDialog(getStage(), server, false, getPossibleParentNames(server), false);

        // Немодальное окно: можно открыть редактирование другой базы,
        // не закрывая уже открытое окно.
        dialog.showNonModal(() -> {
            if (dialog.isOkClicked()) {
                if (dialog.isCentralSelected()
                        && !isExchangeSuffixUnique(server, dialog.getExchangeSuffix())) {
                    showWarning("Суффикс обмена уже используется другой центральной базой.");
                    return;
                }
                String oldName = server.getName();
                dialog.applyToServer(server);
                String newName = server.getName();

                if (oldName != null && !oldName.equals(newName)) {
                    for (ServerInfo s : servers) {
                        if (oldName.equals(s.getParentName())) {
                            s.setParentName(newName);
                        }
                    }
                }
                rebuildTree();
                saveServers();
                selectByName(server.getName());
            }
        });
    }

    @FXML
    private void onDelete() {
        ServerInfo selected = getSelectedServer();
        if (selected == null) {
            showWarning("Выберите сервер для удаления.");
            return;
        }
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION);
        confirm.setTitle("Удаление");
        confirm.setHeaderText("Удалить сервер \"" + selected.getName() + "\"?");
        confirm.showAndWait().ifPresent(response -> {
            if (response == ButtonType.OK) {
                servers.remove(selected);
                rebuildTree();
                saveServers();
            }
        });
    }

    @FXML
    private void onReadDatabase() {
        ServerInfo selected = getSelectedServer();
        if (selected == null || !selected.isCentral()) {
            showWarning("Выберите центральный сервер для чтения базы данных.");
            return;
        }
        if (isBlank(selected.getIp()) || isBlank(selected.getDatabaseName())) {
            showWarning("У выбранного сервера не заполнены IP-адрес или имя базы данных.");
            return;
        }

        DbLoginDialog loginDialog = new DbLoginDialog(getStage());
        loginDialog.showAndWait();
        if (!loginDialog.isOkClicked()) return;

        try {
            DatabaseReader.QueryResult result = DatabaseReader.readDbSetTable(
                    selected.getIp(), selected.getDatabaseName(),
                    loginDialog.getUsername(), loginDialog.getPassword());

            List<DbSetRow> confirmedRows = new ArrayList<>();
            String serverInfo = selected.getComputerName() + " (" + selected.getIp() + ")";
            DatabaseResultWindow window = new DatabaseResultWindow(getStage(), result, serverInfo, selected.getDatabaseName(), confirmedRows);
            window.showAndWait();

            if (confirmedRows.isEmpty()) return;

            List<ServerInfo> newServers = new ArrayList<>();
            for (DbSetRow row : confirmedRows) {
                ServerInfo s = new ServerInfo();
                s.setName(row.get("dbdescr"));
                s.setDbSign(row.get("DBSIGN"));
                s.setComputerName("");
                s.setIp("");
                s.setProgram1CPath("");
                s.setDatabasePath("");
                s.setDatabaseName("");
                s.setCentral(false);
                s.setParentName(selected.getName());
                newServers.add(s);
            }

            servers.addAll(newServers);
            rebuildTree();
            saveServers();

            TreeItem<ServerInfo> parentItem = findTreeItem(treeTableView.getRoot(), selected.getName());
            if (parentItem != null) {
                parentItem.setExpanded(true);
                treeTableView.getSelectionModel().select(parentItem);
            }

        } catch (SQLException e) {
            showWarning("Не удалось прочитать базу данных:\n" + e.getMessage());
        }
    }

    private void openDialog(ServerInfo server, boolean readOnly) {
        boolean effectiveReadOnly = readOnly || server.isCentral();
        ServerEditDialog dialog = new ServerEditDialog(getStage(), server, effectiveReadOnly, getPossibleParentNames(server));
        dialog.showAndWait();

        if (!effectiveReadOnly && dialog.isOkClicked()) {
            dialog.applyToServer(server);
            rebuildTree();
            saveServers();
            selectByName(server.getName());
        }
    }

    private void selectByName(String name) {
        if (name == null) return;
        TreeItem<ServerInfo> item = findTreeItem(treeTableView.getRoot(), name);
        if (item != null) {
        	treeTableView.getSelectionModel().select(item);
        }
    }

    private boolean isFullyFilled(ServerInfo s) {
        return notBlank(s.getName()) && notBlank(s.getDbSign()) && notBlank(s.getComputerName())
                && notBlank(s.getIp()) && notBlank(s.getProgram1CPath())
                && notBlank(s.getDatabasePath()) && notBlank(s.getDatabaseName());
    }

    private boolean notBlank(String s) { return s != null && !s.isBlank(); }
    private boolean isBlank(String s) { return s == null || s.isBlank(); }

    /** Суффикс обмена уникален среди центральных баз (без учёта регистра). */
    private boolean isExchangeSuffixUnique(ServerInfo current, String suffix) {
        if (isBlank(suffix)) return false;
        String candidate = suffix.trim();
        for (ServerInfo s : servers) {
            if (s == current || !s.isCentral() || isBlank(s.getExchangeSuffix())) continue;
            if (s.getExchangeSuffix().trim().equalsIgnoreCase(candidate)) return false;
        }
        return true;
    }

    private void saveServers() {
        try {
            ServerStorage.save(servers);
        } catch (IOException e) {
            showWarning("Не удалось сохранить список серверов:\n" + e.getMessage());
        }
    }

    private void showWarning(String message) {
        Alert alert = new Alert(Alert.AlertType.WARNING);
        alert.setTitle("Внимание");
        alert.setHeaderText(null);
        alert.setContentText(message);
        alert.showAndWait();
    }

    private void showInformation(String message) {
        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle("Готово");
        alert.setHeaderText(null);
        alert.setContentText(message);
        alert.showAndWait();
    }

    private void onStopPeripheral(ServerInfo peripheral) {
        if (peripheral == null || peripheral.isCentral()) return;
        ServerInfo central = findCentralFor(peripheral);
        if (central == null) {
            showWarning("Не найдена центральная база для " + peripheral.getName());
            return;
        }
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION);
        confirm.setTitle("Остановить ПБ");
        confirm.setHeaderText(null);
        confirm.setContentText("Остановить все действия с ПБ «" + peripheral.getName() + "»?\n\n"
                + "Текущий обмен будет прерван в приложении, конфигуратор 1С "
                + "не завершается, отложенные попытки удалены, Temp очищен, "
                + "блокировка снята.");
        java.util.Optional<ButtonType> answer = confirm.showAndWait();
        if (answer.isEmpty() || answer.get() != ButtonType.OK) return;

        if (autoExchange != null) {
            autoExchange.setEnabled(peripheral, false);
        }
        Task<Boolean> stopTask = new Task<>() {
            @Override
            protected Boolean call() {
                return ExchangeService.stopPeripheral(central, peripheral);
            }
        };
        stopTask.setOnSucceeded(e -> {
            refreshTreeSafely();
            if (Boolean.TRUE.equals(stopTask.getValue())) {
                showInformation("Действия с ПБ «" + peripheral.getName()
                        + "» остановлены. Конфигуратор 1С не завершался.");
            } else {
                showWarning("Не удалось подтвердить завершение конфигуратора 1С для ПБ «"
                        + peripheral.getName() + "». Проверьте журнал.");
            }
        });
        stopTask.setOnFailed(e -> {
            Throwable ex = stopTask.getException();
            AppLogger.error("Ошибка остановки ПБ «" + peripheral.getName() + "»: "
                    + (ex == null ? "неизвестно" : ex.getMessage()));
            showWarning("Ошибка остановки ПБ: "
                    + (ex == null ? "неизвестно" : ex.getMessage()));
        });
        Thread thread = new Thread(stopTask, "Stop-" + peripheral.getName());
        thread.setDaemon(true);
        thread.start();
    }

    private void onStopCentral(ServerInfo central) {
        if (central == null || !central.isCentral()) return;
        List<ServerInfo> children = findChildren(central);
        if (children.isEmpty()) {
            showWarning("У сервера \"" + central.getName() + "\" нет подчинённых баз.");
            return;
        }
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION);
        confirm.setTitle("Остановить операции ЦБ");
        confirm.setHeaderText(null);
        confirm.setContentText("Остановить все операции для ЦБ «" + central.getName()
                + "»?\n\nБудут остановлены активные и отложенные обмены всех её ПБ.");
        java.util.Optional<ButtonType> answer = confirm.showAndWait();
        if (answer.isEmpty() || answer.get() != ButtonType.OK) return;

        if (autoExchange != null) {
            for (ServerInfo child : children) {
                autoExchange.setEnabled(child, false);
            }
        }
        Task<Boolean> stopTask = new Task<>() {
            @Override
            protected Boolean call() {
                boolean all = true;
                for (ServerInfo child : children) {
                    all &= ExchangeService.stopPeripheral(central, child);
                }
                return all;
            }
        };
        stopTask.setOnSucceeded(e -> {
            refreshTreeSafely();
            if (Boolean.TRUE.equals(stopTask.getValue())) {
                showInformation("Операции ЦБ «" + central.getName()
                        + "» остановлены. Конфигураторы 1С не завершались.");
            } else {
                showWarning("Не для всех ПБ ЦБ «" + central.getName()
                        + "» подтверждено завершение 1С. Проверьте журнал.");
            }
        });
        stopTask.setOnFailed(e -> {
            Throwable ex = stopTask.getException();
            AppLogger.error("Ошибка остановки операций ЦБ «" + central.getName() + "»: "
                    + (ex == null ? "неизвестно" : ex.getMessage()));
            showWarning("Ошибка остановки операций ЦБ: "
                    + (ex == null ? "неизвестно" : ex.getMessage()));
        });
        Thread thread = new Thread(stopTask, "StopCentral-" + central.getName());
        thread.setDaemon(true);
        thread.start();
    }

    private Stage getStage() {
        return (Stage) treeTableView.getScene().getWindow();
    }

    private List<ServerInfo> findChildren(ServerInfo parent) {
        List<ServerInfo> result = new ArrayList<>();
        for (ServerInfo s : servers) {
            if (parent.getName() != null && parent.getName().equals(s.getParentName())) {
                result.add(s);
            }
        }
        return result;
    }

    /** Центральная база для указанной ПБ (по имени родителя). */
    private ServerInfo findCentralFor(ServerInfo peripheral) {
        if (peripheral == null) return null;
        for (ServerInfo s : servers) {
            if (s.isCentral() && s.getName() != null
                    && s.getName().equals(peripheral.getParentName())) {
                return s;
            }
        }
        return null;
    }

    /** Подписи пунктов подменю «Центр» и «Периферия» для выбранной ПБ. */
    private static void updatePeripheralExchangeMenuTexts(ServerInfo peripheral,
            MenuItem unloadForPeripheryItem, MenuItem sendToPeripheryItem,
            MenuItem loadToPeripheryItem, MenuItem exchangeCenterToPeripheryItem,
            MenuItem unloadForCenterItem, MenuItem sendToCenterItem,
            MenuItem loadToCenterItem, MenuItem exchangePeripheryToCenterItem) {
        String sign = peripheral.getDbSign() == null ? "" : peripheral.getDbSign().trim();
        unloadForPeripheryItem.setText("Выгрузить данные для периферии " + sign);
        sendToPeripheryItem.setText("Отправить файл " + sign
                + "0.zip на периферию " + sign);
        loadToPeripheryItem.setText("Загрузить данные в периферию " + sign);
        exchangeCenterToPeripheryItem.setText("Выгрузить из Центра - Загрузить в ПБ " + sign);
        unloadForCenterItem.setText("Выгрузить данные из периферии " + sign);
        sendToCenterItem.setText("Отправить файл " + sign + "1.zip в Центр");
        loadToCenterItem.setText("Загрузить данные из " + sign + " в Центр");
        exchangePeripheryToCenterItem.setText("Выгрузить из " + sign
                + " - Загрузить в Центр");
    }

    /**
     * Запускает действие обмена для одной ПБ в фоновом потоке. Центральная
     * база ищется по родителю выбранной ПБ.
     */
    private void runPeripheralExchange(ServerInfo peripheral, String actionTitle,
            Function<ServerInfo, ExchangeService.ExchangeResult> operation) {
        ServerInfo central = findCentralFor(peripheral);
        if (central == null) {
            showWarning("Не найдена центральная база для " + peripheral.getName());
            return;
        }
        Task<Void> task = new Task<>() {
            @Override
            protected Void call() {
                StageTimer.resetRegistry();
                ExchangeService.ExchangeResult result = operation.apply(central);
                if (!result.isSuccess()) {
                    AppLogger.error(actionTitle + " для " + peripheral.getName()
                            + " завершилась ошибкой: " + result.getMessage());
                }
                return null;
            }
        };
        task.setOnFailed(e -> {
            Throwable ex = task.getException();
            String message = ex == null ? "неизвестно" : ex.getMessage();
            AppLogger.error("Критическая ошибка в фоновом потоке (" + actionTitle
                    + " для " + peripheral.getName() + "): " + message);
            javafx.application.Platform.runLater(() -> showWarning(
                    "Произошла ошибка: " + message + ". Подробности в журнале."));
        });
        Thread thread = new Thread(task, "PeripheralExchange-" + peripheral.getDbSign());
        thread.setDaemon(true);
        thread.start();
    }

    // ============================================================
    //  ОБМЕН ДАННЫМИ (UI-обёртки)
    // ============================================================

    private void onUnloadData(ServerInfo centralServer) {
        List<ServerInfo> children = findChildren(centralServer);
        if (children.isEmpty()) {
            showWarning("У сервера \"" + centralServer.getName() + "\" нет подчинённых баз.");
            return;
        }

        SelectChildServersWindow window = new SelectChildServersWindow(getStage(), "Выгрузка данных: " + centralServer.getName(), children);
        window.showAndWait();

        if (!window.isOkClicked()) return;

        List<ServerInfo> selected = window.getSelectedServers();
        if (selected.isEmpty()) return;

        Task<Void> unloadTask = new Task<>() {
            @Override
            protected Void call() {
                // Обнуляем реестр этапов: сводка будет только по этой операции
                StageTimer.resetRegistry();

                ExchangeService.ExchangeResult result = ExchangeService.unloadFromCentralOnly(centralServer, selected);
                if (!result.isSuccess()) {
                    // Убрали showWarning, просто дублируем ошибку в лог (если она не была залогирована)
                    //AppLogger.error("Процесс завершен с ошибкой: " + result.getMessage());
                }

                // Итоговая строка по операции
                StageTimer.reportAll("Выгрузка из центра", result.isSuccess());
                return null;
            }
        };

        unloadTask.setOnFailed(e -> {
            Throwable ex = unloadTask.getException();
            AppLogger.error("Критическая ошибка в фоновом потоке: " + ex.getMessage());
            javafx.application.Platform.runLater(() -> showWarning("Произошла ошибка при выгрузке. Подробности в логе."));
        });

        Thread thread = new Thread(unloadTask);
        thread.setDaemon(true);
        thread.start();

        AppLogger.info("Процесс выгрузки запущен в фоновом режиме.");
    }

    /** Загрузка ранее выгруженных файлов ЦБ в выбранные ПБ. */
    private void onLoadToPeriphery(ServerInfo centralServer) {
        List<ServerInfo> children = findChildren(centralServer);
        if (children.isEmpty()) {
            showWarning("У сервера \"" + centralServer.getName() + "\" нет подчинённых баз.");
            return;
        }

        SelectChildServersWindow window = new SelectChildServersWindow(getStage(),
                "Загрузка в периферию: " + centralServer.getName(), children);
        window.showAndWait();
        if (!window.isOkClicked()) return;
        List<ServerInfo> selected = window.getSelectedServers();
        if (selected.isEmpty()) return;

        Task<Void> loadTask = new Task<>() {
            @Override
            protected Void call() {
                ExchangeService.ExchangeResult result =
                        ExchangeService.loadToPeripherals(centralServer, selected);
                if (!result.isSuccess()) {
                    AppLogger.error("Загрузка в периферию: " + result.getMessage());
                }
                return null;
            }
        };
        loadTask.setOnFailed(e -> {
            Throwable ex = loadTask.getException();
            AppLogger.error("Критическая ошибка в фоновом потоке: " + ex.getMessage());
            javafx.application.Platform.runLater(() -> showWarning(
                    "Произошла ошибка при загрузке в периферию. Подробности в логе."));
        });
        Thread thread = new Thread(loadTask);
        thread.setDaemon(true);
        thread.start();
    }

    /** Вспомогательный метод для копирования текста в буфер обмена. */
    private void copyToClipboard(String text) {
        javafx.scene.input.Clipboard clipboard = javafx.scene.input.Clipboard.getSystemClipboard();
        javafx.scene.input.ClipboardContent content = new javafx.scene.input.ClipboardContent();
        content.putString(text);
        clipboard.setContent(content);
    }

    private void onPingServer(ServerInfo server) {
        if (isBlank(server.getIp())) {
            showWarning("У сервера \"" + server.getName() + "\" не заполнен IP-адрес.");
            return;
        }

        AppLogger.operation("Проверка доступности: " + server.getName()
                + " (" + server.getIp() + ")");

        Task<Void> pingTask = new Task<>() {
            @Override
            protected Void call() {
                if (ServerAvailabilityChecker.isAvailableThorough(server)) {
                    AppLogger.result("Сервер " + server.getIp()
                            + " ДОСТУПЕН (Ping прошел успешно).");
                } else {
                    AppLogger.warn("Сервер " + server.getIp()
                            + " НЕДОСТУПЕН (Ping не прошел).");
                }
                return null;
            }
        };

        Thread thread = new Thread(pingTask);
        thread.setDaemon(true);
        thread.start();
    }

    /** Текст колонки «Автообмен»: идёт обмен, блокировка или обратный отсчёт. */
    private String autoExchangeText(ServerInfo server) {
        if (server == null || server.isCentral()) return "";
        if (ExchangeService.isExchangeActive(server)) return "Идет обмен";
        if (BlockedServers.isBlocked(server)) return "заблокирован";
        if (autoExchange == null || !autoExchange.isEnabled(server)) return "";
        if (autoExchange.isWaitingForPing(server)) return "ждёт связи";
        long seconds = autoExchange.secondsUntilNextRun(server);
        if (seconds < 0) return "";
        long rounded = (seconds / 5) * 5;
        return (rounded / 60) + " мин, " + (rounded % 60) + " сек";
    }

    /**
     * Разница в минутах между текущим временем и временем файла
     * "<dbSign>1.zip" в сетевой папке PC центральной базы.
     * Сетевой путь задаётся в реквизите "Сетевой путь" центральной записи.
     */
    private String formatExchangeState(ServerInfo server) {
        if (server == null || server.isCentral()) return "";
        boolean auto = autoExchange != null && autoExchange.isEnabled(server);
        ExchangeState state = ExchangeStateStore.get(server);
        if (state == null || state.getStage() == null || state.getStatus() == null) {
            return auto ? "авто • ожидание обмена" : "";
        }
        String status;
        switch (state.getStatus()) {
            case RUNNING: status = "выполняется"; break;
            case SUCCESS: status = "успешно"; break;
            case FAILED: status = "ошибка"; break;
            case SKIPPED: status = "пропущено"; break;
            case INTERRUPTED: status = "прервано"; break;
            default: status = state.getStatus().name();
        }
        String time = "";
        String dateTime = state.getFinishedAt() != null ? state.getFinishedAt() : state.getStartedAt();
        if (dateTime != null && dateTime.length() >= 16) time = dateTime.substring(11, 16);
        String message = state.getMessage() == null ? "" : state.getMessage().replaceAll("[\\r\\n]+", " ").trim();
        if (state.getStatus() == ExchangeStatus.RUNNING || "Выполняется".equalsIgnoreCase(message)) message = "";
        if (message.length() > 65) message = message.substring(0, 62) + "...";
        return (auto ? "авто • " : "") + state.getStage().getTitle() + " • " + status
                + (time.isBlank() ? "" : " • " + time)
                + (message.isBlank() ? "" : " • " + message);
    }

    private String buildStateTooltip(ExchangeState state) {
        StringBuilder sb = new StringBuilder();
        sb.append(state.getStage() == null ? "Этап неизвестен" : state.getStage().getTitle());
        sb.append("\nСтатус: ").append(state.getStatus());
        if (state.getStartedAt() != null) sb.append("\nНачало: ").append(state.getStartedAt());
        if (state.getFinishedAt() != null) sb.append("\nЗавершение: ").append(state.getFinishedAt());
        if (state.getAttempt() > 0) sb.append("\nПопытка: ").append(state.getAttempt());
        if (state.getOperationId() != null) sb.append("\nОперация: ").append(state.getOperationId());
        if (state.getMessage() != null && !state.getMessage().isBlank()) sb.append("\n").append(state.getMessage());
        return sb.toString();
    }

    private String getLastInfo(ServerInfo s) {
        if (s == null || s.isCentral()) return "";

        String sign = (s.getDbSign() == null) ? null : s.getDbSign().trim();
        if (isBlank(sign) || isBlank(s.getParentName())) return "";

        // Находим центральную базу — родителя этого листа
        ServerInfo central = null;
        for (ServerInfo c : servers) {
            if (c.isCentral() && c.getName() != null && c.getName().equals(s.getParentName())) {
                central = c;
                break;
            }
        }
        if (central == null || isBlank(central.getNetworkPath())) return "";

        // Папка PC: сетевой путь + "\PC" (завершающий слэш в реквизите не мешает)
        File pcDir = new File(central.getNetworkPath().trim(), "PC");
        File zipFile = new File(pcDir, sign + "1.zip");

        if (!zipFile.isFile()) return "";

        long m = (System.currentTimeMillis() - zipFile.lastModified()) / 60000;
        String form;
        long mod10 = m % 10, mod100 = m % 100;
        if (mod10 == 1 && mod100 != 11) form = "минута";
        else if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) form = "минуты";
        else form = "минут";
        return m + " " + form;
    }
}
