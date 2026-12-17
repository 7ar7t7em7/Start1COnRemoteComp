package aaaStart1COnRemoteComp;

import java.util.List;

import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Priority;
import javafx.stage.Modality;
import javafx.stage.Stage;

/**
 * Диалог создания/редактирования/просмотра ServerInfo.
 */
public class ServerEditDialog {

    private final Stage stage;
    private final ServerInfo server;
    private boolean okClicked = false;

    // Поля формы
    private ComboBox<String> parentComboBox;
    private TextField dbSignField;
    private TextField nameField;
    private TextField computerNameField;
    private TextField ipField;
    private TextField program1CPathField;
    private TextField databasePathField;
    private TextField databaseNameField;
    private CheckBox centralCheckBox;
    private TextField smbUserField;
    private PasswordField smbPasswordField;
    private CheckBox usePsExecCheckBox;
    private TextField shareNameField; // НОВОЕ ПОЛЕ: Имя шары
    private TextField networkPathField; // Сетевой путь к папке PC
    private TextField intervalField; // Интервал автообмена в минутах
    private TextField maxLoadField; // Лимит этапа загрузки в минутах (только у ПБ)
    private TextField exchangeSuffixField; // Суффикс имён файлов обмена (только у ЦБ)

    public ServerEditDialog(Stage owner, ServerInfo server, boolean readOnly, List<String> possibleParents) {
        this(owner, server, readOnly, possibleParents, true);
    }

    /**
     * @param modal true — окно блокирует основное приложение; false — окно немодальное
     */
    public ServerEditDialog(Stage owner, ServerInfo server, boolean readOnly,
            List<String> possibleParents, boolean modal) {
        this.server = server;
        this.stage = new Stage();
        stage.initOwner(owner);
        stage.initModality(modal ? Modality.WINDOW_MODAL : Modality.NONE);
        stage.setTitle(readOnly ? "Просмотр сервера" : (server == null ? "Новый сервер" : "Редактирование сервера"));

        GridPane grid = new GridPane();
        grid.setPadding(new Insets(10));
        grid.setHgap(10);
        grid.setVgap(8);

        ColumnConstraints col0 = new ColumnConstraints();
        col0.setMinWidth(150);
        ColumnConstraints col1 = new ColumnConstraints();
        col1.setHgrow(Priority.ALWAYS);
        grid.getColumnConstraints().addAll(col0, col1);
        
        dbSignField = new TextField(); dbSignField.setMaxWidth(Double.MAX_VALUE);
        nameField = new TextField(); nameField.setMaxWidth(Double.MAX_VALUE);
        computerNameField = new TextField(); computerNameField.setMaxWidth(Double.MAX_VALUE);
        ipField = new TextField(); ipField.setMaxWidth(Double.MAX_VALUE);
        program1CPathField = new TextField(); program1CPathField.setMaxWidth(Double.MAX_VALUE);
        databasePathField = new TextField(); databasePathField.setMaxWidth(Double.MAX_VALUE);
        databaseNameField = new TextField(); databaseNameField.setMaxWidth(Double.MAX_VALUE);
        parentComboBox = new ComboBox<>();  
        centralCheckBox = new CheckBox("Центральный сервер");
        usePsExecCheckBox = new CheckBox("Использовать PsExec (обход блокировки WMI)");
        smbUserField = new TextField(); smbUserField.setMaxWidth(Double.MAX_VALUE);
        smbPasswordField = new PasswordField(); smbPasswordField.setMaxWidth(Double.MAX_VALUE);
        shareNameField = new TextField(); shareNameField.setMaxWidth(Double.MAX_VALUE); // Инициализация поля шары
        networkPathField = new TextField(); networkPathField.setMaxWidth(Double.MAX_VALUE);
        intervalField = new TextField(); intervalField.setMaxWidth(Double.MAX_VALUE);
        intervalField.setPromptText("пусто = " + ServerInfo.DEFAULT_INTERVAL_MINUTES + " мин");
        maxLoadField = new TextField(); maxLoadField.setMaxWidth(Double.MAX_VALUE);
        maxLoadField.setPromptText("1–" + ServerInfo.MAX_LOAD_MINUTES_LIMIT
                + " мин, пусто = " + ServerInfo.DEFAULT_MAX_LOAD_MINUTES);
        exchangeSuffixField = new TextField(); exchangeSuffixField.setMaxWidth(Double.MAX_VALUE);
        exchangeSuffixField.setPromptText("5–10 символов, например CB1");
        
        grid.add(new Label("Наименование:"), 0, 0);   grid.add(nameField, 1, 0);
        grid.add(new Label("Имя компьютера:"), 0, 1); grid.add(computerNameField, 1, 1);
        grid.add(new Label("IP-адрес:"), 0, 2);       grid.add(ipField, 1, 2);
        grid.add(new Label("Путь к 1С 7.7:"), 0, 3);  grid.add(program1CPathField, 1, 3);
        grid.add(new Label("Путь к базе:"), 0, 4);    grid.add(databasePathField, 1, 4);
        grid.add(new Label("Имя БД:"), 0, 5);         grid.add(databaseNameField, 1, 5);
        grid.add(new Label("DBSIGN:"), 0, 6);         grid.add(dbSignField, 1, 6);
        grid.add(new Label("Родитель:"), 0, 7);       grid.add(parentComboBox, 1, 7);
        grid.add(new Label("Логин SMB/WMI:"), 0, 8);  grid.add(smbUserField, 1, 8);
        grid.add(new Label("Пароль SMB/WMI:"), 0, 9); grid.add(smbPasswordField, 1, 9);
        
        // Добавляем поле имени шары
        grid.add(new Label("Имя шары (SMB):"), 0, 10); grid.add(shareNameField, 1, 10);
        grid.add(new Label("Сетевой путь:"), 0, 11); grid.add(networkPathField, 1, 11);

        grid.add(centralCheckBox, 1, 12);
        grid.add(usePsExecCheckBox, 1, 13);
        grid.add(new Label("Интервал обмена (мин):"), 0, 14); grid.add(intervalField, 1, 14);
        grid.add(new Label("MAX продолжительность Загрузки (мин):"), 0, 15); grid.add(maxLoadField, 1, 15);
        grid.add(new Label("Суффикс обмена (5–10):"), 0, 16); grid.add(exchangeSuffixField, 1, 16);

        Button okButton = new Button("OK");
        Button cancelButton = new Button("Отмена");

        okButton.setOnAction(e -> {
            if (isInputValid()) {
                okClicked = true;
                stage.close();
            }
        });
        cancelButton.setOnAction(e -> stage.close());

        javafx.scene.layout.HBox buttons = new javafx.scene.layout.HBox(10, okButton, cancelButton);
        buttons.setPadding(new Insets(10, 10, 10, 10));

        javafx.scene.layout.VBox root = new javafx.scene.layout.VBox(grid, buttons);
        Scene scene = new Scene(root, 480, 650); // Увеличили высоту
        stage.setScene(scene);
        
        scene.getAccelerators().put(new KeyCodeCombination(KeyCode.ESCAPE), () -> stage.close());
        if (!readOnly) {
            scene.getAccelerators().put(new KeyCodeCombination(KeyCode.ENTER), () -> okButton.fire());
        }

        if (readOnly) {
            computerNameField.setEditable(false);
            ipField.setEditable(false);
            program1CPathField.setEditable(false);
            databasePathField.setEditable(false);
            databaseNameField.setEditable(false);
            dbSignField.setEditable(false);
            centralCheckBox.setDisable(true);
            okButton.setDisable(true);
            cancelButton.setText("Закрыть");
            parentComboBox.setDisable(true);
            smbUserField.setEditable(false);
            smbPasswordField.setEditable(false);
            shareNameField.setEditable(false);
            networkPathField.setEditable(false);
            intervalField.setEditable(false);
            maxLoadField.setEditable(false);
            exchangeSuffixField.setEditable(false);
        }

        if (server != null) {
            nameField.setText(server.getName());
            computerNameField.setText(server.getComputerName());
            ipField.setText(server.getIp());
            program1CPathField.setText(server.getProgram1CPath());
            databasePathField.setText(server.getDatabasePath());
            databaseNameField.setText(server.getDatabaseName());
            centralCheckBox.setSelected(server.isCentral());
            dbSignField.setText(server.getDbSign());
            parentComboBox.setValue(server.getParentName());
            smbUserField.setText(server.getSmbUser());
            smbPasswordField.setText(server.getSmbPassword());
            usePsExecCheckBox.setSelected(server.isUsePsExec());
            shareNameField.setText(server.getShareName()); // Загружаем имя шары
            networkPathField.setText(server.getNetworkPath());
            intervalField.setText(server.getIntervalMinutes() > 0
                    ? String.valueOf(server.getIntervalMinutes()) : "");
            maxLoadField.setText(server.getMaxLoadMinutes() > 0
                    ? String.valueOf(server.getMaxLoadMinutes()) : "");
            exchangeSuffixField.setText(server.getExchangeSuffix());
        }

        centralCheckBox.selectedProperty().addListener((obs, oldVal, newVal) -> {
            exchangeSuffixField.setDisable(!newVal);
            maxLoadField.setDisable(newVal);
        });
        exchangeSuffixField.setDisable(!centralCheckBox.isSelected());
        maxLoadField.setDisable(centralCheckBox.isSelected());
    }

    private boolean isInputValid() {
        String error = "";
        if (dbSignField.getText() == null || dbSignField.getText().isBlank()) error += "Не заполнен DBSIGN.\n";
        if (nameField.getText() == null || nameField.getText().isBlank()) error += "Не заполнено наименование.\n";
        if (computerNameField.getText() == null || computerNameField.getText().isBlank()) error += "Не заполнено имя компьютера.\n";
        if (ipField.getText() == null || ipField.getText().isBlank()) error += "Не заполнен IP-адрес.\n";

        if (centralCheckBox.isSelected()
                && !ServerInfo.isValidExchangeSuffix(exchangeSuffixField.getText())) {
            error += "Суффикс обмена: от 5 до 10 символов (латиница, цифры, '_', '-').\n";
        }

        String intervalText = intervalField.getText() == null ? "" : intervalField.getText().trim();
        if (!intervalText.isEmpty()) {
            try {
                int minutes = Integer.parseInt(intervalText);
                if (minutes < 1 || minutes > 1440) {
                    error += "Интервал обмена должен быть от 1 до 1440 минут "
                            + "(пусто — " + ServerInfo.DEFAULT_INTERVAL_MINUTES + " мин).\n";
                }
            } catch (NumberFormatException e) {
                error += "Интервал обмена должен быть целым числом минут.\n";
            }
        }

        String maxLoadText = maxLoadField.getText() == null ? "" : maxLoadField.getText().trim();
        if (!centralCheckBox.isSelected() && !maxLoadText.isEmpty()) {
            try {
                int minutes = Integer.parseInt(maxLoadText);
                if (minutes < 1 || minutes > ServerInfo.MAX_LOAD_MINUTES_LIMIT) {
                    error += "MAX продолжительность Загрузки должна быть от 1 до "
                            + ServerInfo.MAX_LOAD_MINUTES_LIMIT + " минут (пусто — "
                            + ServerInfo.DEFAULT_MAX_LOAD_MINUTES + " мин).\n";
                }
            } catch (NumberFormatException e) {
                error += "MAX продолжительность Загрузки должна быть целым числом минут.\n";
            }
        }

        if (error.isEmpty()) return true;
        
        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.setTitle("Ошибка ввода");
        alert.setHeaderText("Заполните обязательные поля");
        alert.setContentText(error);
        alert.showAndWait();
        return false;
    }

    public void applyToServer(ServerInfo s) {
        s.setName(nameField.getText());
        s.setComputerName(computerNameField.getText());
        s.setIp(ipField.getText());
        s.setProgram1CPath(program1CPathField.getText());
        s.setDatabasePath(databasePathField.getText());
        s.setDatabaseName(databaseNameField.getText());
        s.setDbSign(dbSignField.getText());
        s.setCentral(centralCheckBox.isSelected());
        s.setParentName(parentComboBox.getValue());
        s.setSmbUser(smbUserField.getText());
        s.setSmbPassword(smbPasswordField.getText());
        s.setUsePsExec(usePsExecCheckBox.isSelected());
        s.setShareName(shareNameField.getText()); // Сохраняем имя шары
        s.setNetworkPath(networkPathField.getText());
        s.setIntervalMinutes(readIntervalMinutes());
        s.setMaxLoadMinutes(centralCheckBox.isSelected() ? 0 : readMaxLoadMinutes());
        s.setExchangeSuffix(centralCheckBox.isSelected()
                ? exchangeSuffixField.getText() : null);
    }

    /** Пустое поле — 0, то есть интервал по умолчанию. */
    private int readIntervalMinutes() {
        String text = intervalField.getText();
        if (text == null || text.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Пустое поле — 0, то есть лимит загрузки по умолчанию (5 минут). */
    private int readMaxLoadMinutes() {
        String text = maxLoadField.getText();
        if (text == null || text.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public boolean isOkClicked() { return okClicked; }

    public String getExchangeSuffix() {
        return exchangeSuffixField == null ? null : exchangeSuffixField.getText();
    }

    public boolean isCentralSelected() {
        return centralCheckBox != null && centralCheckBox.isSelected();
    }

    /**
     * Открывает окно без блокировки основного приложения.
     * Результат обрабатывается после закрытия окна.
     */
    public void showNonModal(Runnable onHidden) {
        stage.setOnHidden(event -> {
            if (onHidden != null) {
                onHidden.run();
            }
        });
        stage.show();
    }

    public void showAndWait() { stage.showAndWait(); }
}
