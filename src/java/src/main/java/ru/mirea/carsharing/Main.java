package ru.mirea.carsharing;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;

public final class Main {
    private Main() {}

    public static void main(String[] args) {
        try {
            var completion = new RentalCompletion();
            if (args.length > 0 && (args[0].equals("finish") || args[0].equals("show"))) {
                runDatabaseCommand(args, completion);
            } else if (args.length <= 1) {
                var path = Path.of(args.length == 0 ? "data.json" : args[0]);
                var data = new JsonReader().read(path);
                for (var rental : data.rentals()) {
                    print(completion.calculate(rental, data.zones(), data.surchargeTypes(), data.views()));
                }
            } else {
                throw new IllegalArgumentException("Укажите finish ID, show ID или путь к JSON");
            }
        } catch (IOException | IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        } catch (SQLException e) {
            System.err.println("Ошибка базы данных (SQLSTATE %s)".formatted(e.getSQLState()));
            System.exit(1);
        }
    }

    private static void runDatabaseCommand(String[] args, RentalCompletion completion) throws SQLException {
        if (args.length != 2) {
            throw new IllegalArgumentException("Укажите идентификатор аренды: " + args[0] + " ID");
        }
        int id = Integer.parseInt(args[1]);
        try (var connection = DriverManager.getConnection(
                environment("CARSHARING_DB_URL"), environment("CARSHARING_DB_USER"), System.getenv("CARSHARING_DB_PASSWORD"))) {
            if (args[0].equals("finish")) {
                print(completion.finish(connection, id));
                return;
            }
            var saved = new JdbcRentals(connection).findSaved(id);
            System.out.printf("Аренда %d: %s%n", id, saved.cost() == null ? "не рассчитана"
                    : "%s руб., %s".formatted(saved.cost().toPlainString(), zoneDescription(saved.zoneName())));
            for (var surcharge : saved.surcharges()) {
                printSurcharge(surcharge.name(), surcharge.amount().toPlainString());
            }
            System.out.println("  Текущий статус автомобиля: " + saved.carStatus());
        }
    }

    private static String environment(String name) {
        var value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Задайте переменную окружения " + name);
        }
        return value;
    }

    private static void print(RentalCompletion.Result result) {
        var rental = result.rental();
        var booking = rental.booking();
        var car = booking.car();
        var tariff = car.tariff();
        var cost = result.cost();
        System.out.printf("Аренда %d: %s, %s %s, тариф «%s»%n",
                rental.id(), booking.client().fullName(), car.model(), car.plate(), tariff.name());
        System.out.println("  Место завершения: " + zoneDescription(result.zone() == null ? null : result.zone().name()));
        System.out.printf("  Движение: %d мин x %s руб.%n", cost.driveMinutes(), tariff.drivePrice().toPlainString());
        System.out.printf("  Ожидание: %d мин x %s руб.%n", cost.waitMinutes(), tariff.waitPrice().toPlainString());
        for (var surcharge : cost.surcharges()) {
            printSurcharge(surcharge.type().name(), surcharge.amount().toPlainString());
        }
        System.out.printf("  Стоимость поездки: %s руб.%n", cost.total().toPlainString());
        var missing = result.missingViews();
        if (missing == null) {
            System.out.println("  Фотоосмотр при сдаче: отсутствует");
        } else if (missing.isEmpty()) {
            System.out.println("  Фотоосмотр при сдаче: полный");
        } else {
            System.out.println("  Фотоосмотр при сдаче: не хватает: " + String.join(", ", missing));
        }
        System.out.printf("  Статус автомобиля: %s -> %s%n", car.status(), result.updatedCar().status());
    }

    private static String zoneDescription(String name) {
        return name == null ? "вне зон завершения" : "зона «%s»".formatted(name);
    }

    private static void printSurcharge(String name, String amount) {
        System.out.printf("  Доплата «%s»: %s руб.%n", name, amount);
    }
}
