package aaaStart1COnRemoteComp;

/**
 * Точка входа, не наследующая javafx.application.Application.
 * <p>
 * Лаунчер Java проверяет наличие модулей JavaFX только для главного класса,
 * который наследует Application. Запуск через этот класс позволяет стартовать
 * приложению с JavaFX-библиотеками в classpath, без VM-аргументов
 * --module-path / --add-modules.
 */
public class Launcher {

    public static void main(String[] args) {
        MainApp.main(args);
    }
}