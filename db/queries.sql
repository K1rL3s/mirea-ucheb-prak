SELECT r.rental_id, r.finish_lat, r.finish_lon, r.fuel_end, r.zone_id, z.name AS finish_zone, r.cost
FROM rental r
LEFT JOIN zone z USING (zone_id)
ORDER BY r.rental_id;

SELECT s.rental_id, s.surcharge_type_id, t.name, s.amount
FROM surcharge s
JOIN surcharge_type t USING (surcharge_type_id)
ORDER BY s.rental_id, s.surcharge_type_id;

SELECT r.rental_id, i.inspection_id,
       CASE WHEN i.inspection_id IS NULL THEN NULL ELSE ARRAY(
           SELECT v.name FROM photo_view v
           WHERE v.required AND NOT EXISTS (
               SELECT 1 FROM photo p WHERE p.inspection_id = i.inspection_id AND p.view_id = v.view_id
           )
           ORDER BY v.view_id
       ) END AS missing_views
FROM rental r
LEFT JOIN LATERAL (
    SELECT inspection_id FROM inspection
    WHERE rental_id = r.rental_id AND stage = 'сдача'
    ORDER BY inspection_id LIMIT 1
) i ON true
ORDER BY r.rental_id;

SELECT car_id, plate, status FROM car ORDER BY car_id;
