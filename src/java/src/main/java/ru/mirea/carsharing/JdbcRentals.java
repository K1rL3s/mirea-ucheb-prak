package ru.mirea.carsharing;

import ru.mirea.carsharing.domain.billing.SurchargeType;
import ru.mirea.carsharing.domain.fleet.Booking;
import ru.mirea.carsharing.domain.fleet.Car;
import ru.mirea.carsharing.domain.fleet.Client;
import ru.mirea.carsharing.domain.fleet.Tariff;
import ru.mirea.carsharing.domain.geo.Zone;
import ru.mirea.carsharing.domain.geo.ZonePoint;
import ru.mirea.carsharing.domain.inspection.Inspection;
import ru.mirea.carsharing.domain.inspection.Photo;
import ru.mirea.carsharing.domain.inspection.PhotoView;
import ru.mirea.carsharing.domain.rental.DrivingSegment;
import ru.mirea.carsharing.domain.rental.Rental;
import ru.mirea.carsharing.domain.rental.RentalSegment;
import ru.mirea.carsharing.domain.rental.WaitingSegment;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

final class JdbcRentals {
    private final Connection connection;

    JdbcRentals(Connection connection) {
        this.connection = connection;
    }

    Rental lockPending(int id) throws SQLException {
        try (var statement = prepare("""
                SELECT r.rental_id, r.started_at, r.finished_at, r.finish_lat, r.finish_lon, r.fuel_end, r.cost,
                       b.booking_id, b.created_at, b.expires_at, b.status AS booking_status,
                       cl.client_id, cl.full_name, cl.phone, cl.license_number, cl.account_status,
                       c.car_id, c.plate, c.model, c.status AS car_status, c.lat, c.lon, c.fuel_level,
                       t.tariff_id, t.name AS tariff_name, t.drive_price, t.wait_price, t.free_wait_min
                FROM rental r
                JOIN booking b USING (booking_id)
                JOIN client cl USING (client_id)
                JOIN car c USING (car_id)
                JOIN tariff t USING (tariff_id)
                WHERE r.rental_id = ?
                FOR UPDATE OF r, b, c
                """, id); var row = statement.executeQuery()) {
            if (!row.next()) {
                throw missingRental(id);
            }
            if (row.getBigDecimal("cost") != null) {
                throw new IllegalArgumentException("Аренда %d: стоимость уже рассчитана".formatted(id));
            }
            int bookingId = row.getInt("booking_id");
            var bookingStatus = row.getString("booking_status");
            if (!bookingStatus.equals("исполнено")) {
                throw new IllegalArgumentException("Аренда %d: бронирование %d не исполнено".formatted(id, bookingId));
            }
            var finishedAt = time(row, "finished_at");
            if (finishedAt == null) {
                throw new IllegalArgumentException("Аренда %d: не зафиксировано окончание поездки".formatted(id));
            }
            var client = new Client(row.getInt("client_id"), row.getString("full_name"), row.getString("phone"),
                    row.getString("license_number"), row.getString("account_status"));
            var tariff = new Tariff(row.getInt("tariff_id"), row.getString("tariff_name"), row.getBigDecimal("drive_price"),
                    row.getBigDecimal("wait_price"), row.getInt("free_wait_min"));
            var car = new Car(row.getInt("car_id"), row.getString("plate"), row.getString("model"), tariff,
                    row.getString("car_status"), row.getDouble("lat"), row.getDouble("lon"), row.getDouble("fuel_level"));
            var booking = new Booking(bookingId, client, car, time(row, "created_at"), time(row, "expires_at"), bookingStatus);
            return new Rental(id, booking, time(row, "started_at"), finishedAt, row.getDouble("finish_lat"),
                    row.getDouble("finish_lon"), row.getDouble("fuel_end"), null, null, segments(id), inspections(id));
        }
    }

    List<Zone> zones() throws SQLException {
        var zones = new LinkedHashMap<Integer, String>();
        var points = new LinkedHashMap<Integer, List<ZonePoint>>();
        try (var statement = prepare("""
                SELECT z.zone_id, z.name, p.seq_no, p.lat, p.lon
                FROM zone z LEFT JOIN zone_point p USING (zone_id)
                ORDER BY z.zone_id, p.seq_no
                """); var row = statement.executeQuery()) {
            while (row.next()) {
                int zoneId = row.getInt("zone_id");
                zones.putIfAbsent(zoneId, row.getString("name"));
                int seq = row.getInt("seq_no");
                if (!row.wasNull()) {
                    points.computeIfAbsent(zoneId, ignored -> new ArrayList<>())
                            .add(new ZonePoint(seq, row.getDouble("lat"), row.getDouble("lon")));
                }
            }
        }
        return zones.entrySet().stream().map(zone -> new Zone(zone.getKey(), zone.getValue(),
                List.copyOf(points.getOrDefault(zone.getKey(), List.of())))).toList();
    }

    List<PhotoView> photoViews() throws SQLException {
        return select("SELECT view_id, name, required FROM photo_view ORDER BY view_id", this::photoView);
    }

    List<SurchargeType> surchargeTypes() throws SQLException {
        return select("SELECT surcharge_type_id, name, amount FROM surcharge_type ORDER BY surcharge_type_id",
                row -> new SurchargeType(row.getInt("surcharge_type_id"), row.getString("name"), row.getBigDecimal("amount")));
    }

    void save(RentalCompletion.Result result) throws SQLException {
        int id = result.rental().id();
        Integer zoneId = result.zone() == null ? null : result.zone().id();
        update("UPDATE rental SET zone_id = ?, cost = ? WHERE rental_id = ?", zoneId, result.cost().total(), id);
        for (var surcharge : result.cost().surcharges()) {
            update("INSERT INTO surcharge (rental_id, surcharge_type_id, amount) VALUES (?, ?, ?)",
                    id, surcharge.type().id(), surcharge.amount());
        }
        var car = result.updatedCar();
        update("UPDATE car SET status = ? WHERE car_id = ?", car.status(), car.id());
    }

    SavedRental findSaved(int id) throws SQLException {
        try (var statement = prepare("""
                SELECT z.name AS zone_name, r.cost, c.status, t.name AS surcharge_name, s.amount
                FROM rental r
                JOIN booking b USING (booking_id)
                JOIN car c USING (car_id)
                LEFT JOIN zone z USING (zone_id)
                LEFT JOIN surcharge s USING (rental_id)
                LEFT JOIN surcharge_type t USING (surcharge_type_id)
                WHERE r.rental_id = ?
                ORDER BY s.surcharge_type_id
                """, id); var row = statement.executeQuery()) {
            if (!row.next()) {
                throw missingRental(id);
            }
            var cost = row.getBigDecimal("cost");
            var zoneName = row.getString("zone_name");
            var carStatus = row.getString("status");
            List<SavedSurcharge> surcharges = new ArrayList<>();
            do {
                var name = row.getString("surcharge_name");
                if (name != null) {
                    surcharges.add(new SavedSurcharge(name, row.getBigDecimal("amount")));
                }
            } while (row.next());
            return new SavedRental(cost, zoneName, carStatus, List.copyOf(surcharges));
        }
    }

    private List<RentalSegment> segments(int id) throws SQLException {
        return select("""
                SELECT segment_id, mode, started_at, finished_at FROM rental_segment
                WHERE rental_id = ? ORDER BY segment_id
                """, row -> {
            int segmentId = row.getInt("segment_id");
            var start = time(row, "started_at");
            var finish = time(row, "finished_at");
            return switch (row.getString("mode")) {
                case "движение" -> new DrivingSegment(segmentId, start, finish);
                case "ожидание" -> new WaitingSegment(segmentId, start, finish);
                default -> throw new IllegalArgumentException("Некорректный сегмент аренды: " + segmentId);
            };
        }, id);
    }

    private List<Inspection> inspections(int id) throws SQLException {
        var inspections = new LinkedHashMap<Integer, Inspection>();
        try (var statement = prepare("""
                SELECT i.inspection_id, i.stage, i.created_at, p.file_name, p.taken_at, v.view_id, v.name, v.required
                FROM inspection i LEFT JOIN photo p USING (inspection_id) LEFT JOIN photo_view v USING (view_id)
                WHERE i.rental_id = ? ORDER BY i.inspection_id, v.view_id
                """, id); var row = statement.executeQuery()) {
            while (row.next()) {
                int inspectionId = row.getInt("inspection_id");
                var inspection = inspections.get(inspectionId);
                if (inspection == null) {
                    inspection = new Inspection(inspectionId, row.getString("stage"), time(row, "created_at"), new ArrayList<>());
                    inspections.put(inspectionId, inspection);
                }
                if (row.getString("file_name") != null) {
                    inspection.photos().add(new Photo(photoView(row), row.getString("file_name"), time(row, "taken_at")));
                }
            }
        }
        return List.copyOf(inspections.values());
    }

    private PhotoView photoView(ResultSet row) throws SQLException {
        return new PhotoView(row.getInt("view_id"), row.getString("name"), row.getBoolean("required"));
    }

    private LocalDateTime time(ResultSet row, String column) throws SQLException {
        return row.getObject(column, LocalDateTime.class);
    }

    private <T> List<T> select(String sql, ReadRow<T> read, Object... parameters) throws SQLException {
        List<T> result = new ArrayList<>();
        try (var statement = prepare(sql, parameters); var row = statement.executeQuery()) {
            while (row.next()) {
                result.add(read.read(row));
            }
        }
        return List.copyOf(result);
    }

    private void update(String sql, Object... parameters) throws SQLException {
        try (var statement = prepare(sql, parameters)) {
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Ожидалось изменение одной строки");
            }
        }
    }

    private PreparedStatement prepare(String sql, Object... parameters) throws SQLException {
        var statement = connection.prepareStatement(sql);
        try {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            return statement;
        } catch (SQLException e) {
            try {
                statement.close();
            } catch (SQLException closeError) {
                e.addSuppressed(closeError);
            }
            throw e;
        }
    }

    private IllegalArgumentException missingRental(int id) {
        return new IllegalArgumentException("Аренда %d не найдена".formatted(id));
    }

    @FunctionalInterface
    private interface ReadRow<T> {
        T read(ResultSet row) throws SQLException;
    }

    record SavedRental(BigDecimal cost, String zoneName, String carStatus, List<SavedSurcharge> surcharges) {}

    record SavedSurcharge(String name, BigDecimal amount) {}
}
