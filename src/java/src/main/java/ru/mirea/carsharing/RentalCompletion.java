package ru.mirea.carsharing;

import ru.mirea.carsharing.domain.billing.LowFuelRule;
import ru.mirea.carsharing.domain.billing.OutsideZoneRule;
import ru.mirea.carsharing.domain.billing.SurchargeRule;
import ru.mirea.carsharing.domain.billing.SurchargeType;
import ru.mirea.carsharing.domain.billing.TripCost;
import ru.mirea.carsharing.domain.fleet.Car;
import ru.mirea.carsharing.domain.geo.Zone;
import ru.mirea.carsharing.domain.inspection.PhotoView;
import ru.mirea.carsharing.domain.rental.Rental;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class RentalCompletion {
    private final Map<String, SurchargeRule> rules = Stream.<SurchargeRule>of(new OutsideZoneRule(), new LowFuelRule())
            .collect(Collectors.toUnmodifiableMap(SurchargeRule::typeName, Function.identity()));

    Result calculate(Rental rental, List<Zone> zones, List<SurchargeType> types, List<PhotoView> views) {
        var zone = rental.checkFinishZone(zones);
        var cost = rental.calculateTripCost(types, rules, zone);
        var missing = rental.checkInspection(views);
        boolean needsService = missing == null || !missing.isEmpty() || rental.hasLowFuel();
        var updatedCar = rental.booking().car().finishRental(needsService);
        return new Result(rental, zone, cost, missing, updatedCar);
    }

    Result finish(Connection connection, int id) throws SQLException {
        var rentals = new JdbcRentals(connection);
        connection.setAutoCommit(false);
        try {
            var rental = rentals.lockPending(id);
            if (rental.segments().isEmpty()) {
                throw new IllegalArgumentException("Аренда %d: отсутствуют сегменты".formatted(id));
            }
            var result = calculate(rental, rentals.zones(), rentals.surchargeTypes(), rentals.photoViews());
            checkApplicableSurcharges(result);
            rentals.save(result);
            connection.commit();
            return result;
        } catch (SQLException | RuntimeException e) {
            try {
                connection.rollback();
            } catch (SQLException rollbackError) {
                e.addSuppressed(rollbackError);
            }
            throw e;
        }
    }

    record Result(Rental rental, Zone zone, TripCost cost, List<String> missingViews, Car updatedCar) {}

    private void checkApplicableSurcharges(Result result) {
        for (var name : rules.keySet().stream().sorted().toList()) {
            if (rules.get(name).applies(result.rental(), result.zone())
                    && result.cost().surcharges().stream().noneMatch(surcharge -> surcharge.type().name().equals(name))) {
                throw new IllegalArgumentException("Аренда %d: не задана доплата «%s»".formatted(result.rental().id(), name));
            }
        }
    }
}
