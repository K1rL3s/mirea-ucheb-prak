BEGIN;

CREATE TABLE client (
    client_id integer PRIMARY KEY,
    full_name text NOT NULL,
    phone text NOT NULL,
    license_number text NOT NULL UNIQUE,
    account_status text NOT NULL CHECK (account_status IN ('активен', 'заблокирован'))
);

CREATE TABLE tariff (
    tariff_id integer PRIMARY KEY,
    name text NOT NULL,
    drive_price numeric(12,2) NOT NULL CHECK (drive_price >= 0 AND drive_price < 'Infinity'::numeric),
    wait_price numeric(12,2) NOT NULL CHECK (wait_price >= 0 AND wait_price < 'Infinity'::numeric),
    free_wait_min integer NOT NULL CHECK (free_wait_min >= 0)
);

CREATE TABLE car (
    car_id integer PRIMARY KEY,
    tariff_id integer NOT NULL REFERENCES tariff ON DELETE RESTRICT,
    plate text NOT NULL UNIQUE,
    model text NOT NULL,
    status text NOT NULL CHECK (status IN ('свободен', 'забронирован', 'в аренде', 'на обслуживании')),
    lat double precision NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lon double precision NOT NULL CHECK (lon BETWEEN -180 AND 180),
    fuel_level double precision NOT NULL CHECK (fuel_level BETWEEN 0 AND 100)
);

CREATE TABLE zone (
    zone_id integer PRIMARY KEY,
    name text NOT NULL
);

CREATE TABLE zone_point (
    zone_id integer NOT NULL REFERENCES zone ON DELETE CASCADE,
    seq_no integer NOT NULL CHECK (seq_no > 0),
    lat double precision NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lon double precision NOT NULL CHECK (lon BETWEEN -180 AND 180),
    PRIMARY KEY (zone_id, seq_no)
);

CREATE TABLE booking (
    booking_id integer PRIMARY KEY,
    client_id integer NOT NULL REFERENCES client ON DELETE RESTRICT,
    car_id integer NOT NULL REFERENCES car ON DELETE RESTRICT,
    created_at timestamp NOT NULL,
    expires_at timestamp NOT NULL,
    status text NOT NULL CHECK (status IN ('создано', 'отменено', 'исполнено')),
    CHECK (expires_at >= created_at)
);

CREATE TABLE rental (
    rental_id integer PRIMARY KEY,
    booking_id integer NOT NULL UNIQUE REFERENCES booking ON DELETE RESTRICT,
    zone_id integer REFERENCES zone ON DELETE RESTRICT,
    started_at timestamp NOT NULL,
    finished_at timestamp,
    finish_lat double precision CHECK (finish_lat BETWEEN -90 AND 90),
    finish_lon double precision CHECK (finish_lon BETWEEN -180 AND 180),
    fuel_end double precision CHECK (fuel_end BETWEEN 0 AND 100),
    cost numeric(12,2) CHECK (cost >= 0 AND cost < 'Infinity'::numeric),
    CHECK (finished_at >= started_at),
    CHECK (zone_id IS NULL OR cost IS NOT NULL),
    CHECK (
        (finished_at IS NULL AND finish_lat IS NULL AND finish_lon IS NULL AND fuel_end IS NULL
            AND zone_id IS NULL AND cost IS NULL)
        OR (finished_at IS NOT NULL AND finish_lat IS NOT NULL AND finish_lon IS NOT NULL AND fuel_end IS NOT NULL)
    )
);

CREATE TABLE rental_segment (
    segment_id integer PRIMARY KEY,
    rental_id integer NOT NULL REFERENCES rental ON DELETE RESTRICT,
    mode text NOT NULL CHECK (mode IN ('движение', 'ожидание')),
    started_at timestamp NOT NULL,
    finished_at timestamp NOT NULL,
    CHECK (finished_at >= started_at)
);

CREATE TABLE photo_view (
    view_id integer PRIMARY KEY,
    name text NOT NULL UNIQUE,
    required boolean NOT NULL
);

CREATE TABLE inspection (
    inspection_id integer PRIMARY KEY,
    rental_id integer NOT NULL REFERENCES rental ON DELETE RESTRICT,
    stage text NOT NULL CHECK (stage IN ('приём', 'сдача')),
    created_at timestamp NOT NULL
);

CREATE TABLE photo (
    inspection_id integer NOT NULL REFERENCES inspection ON DELETE CASCADE,
    view_id integer NOT NULL REFERENCES photo_view ON DELETE RESTRICT,
    file_name text NOT NULL,
    taken_at timestamp NOT NULL,
    PRIMARY KEY (inspection_id, view_id)
);

CREATE TABLE surcharge_type (
    surcharge_type_id integer PRIMARY KEY,
    name text NOT NULL UNIQUE,
    amount numeric(12,2) NOT NULL CHECK (amount >= 0 AND amount < 'Infinity'::numeric)
);

CREATE TABLE surcharge (
    rental_id integer NOT NULL REFERENCES rental ON DELETE RESTRICT,
    surcharge_type_id integer NOT NULL REFERENCES surcharge_type ON DELETE RESTRICT,
    amount numeric(12,2) NOT NULL CHECK (amount >= 0 AND amount < 'Infinity'::numeric),
    PRIMARY KEY (rental_id, surcharge_type_id)
);

CREATE TABLE payment (
    payment_id integer PRIMARY KEY,
    rental_id integer NOT NULL REFERENCES rental ON DELETE RESTRICT,
    amount numeric(12,2) NOT NULL CHECK (amount >= 0 AND amount < 'Infinity'::numeric),
    paid_at timestamp NOT NULL,
    status text NOT NULL CHECK (status IN ('успешно', 'отказ'))
);

CREATE TABLE claim (
    claim_id integer PRIMARY KEY,
    rental_id integer NOT NULL REFERENCES rental ON DELETE RESTRICT,
    description text NOT NULL,
    amount numeric(12,2) NOT NULL CHECK (amount >= 0 AND amount < 'Infinity'::numeric),
    status text NOT NULL CHECK (status IN ('открыта', 'закрыта')),
    created_at timestamp NOT NULL
);

CREATE INDEX rental_segment_rental_idx ON rental_segment (rental_id, segment_id);
CREATE INDEX inspection_rental_idx ON inspection (rental_id, inspection_id);

COMMIT;
