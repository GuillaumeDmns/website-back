--liquibase formatted sql

--changeset gdamiens:gtfs-trip-patterns
--comment: The distinct stop sequences of each route's trips, built at each GTFS import (gtfs/post_load.sql): a line's page reads them instead of going through every stop time (12 million rows, a second or more for each line)
CREATE TABLE gtfs.trip_patterns (
    route_id     text     NOT NULL,
    direction_id smallint NOT NULL,
    stops        text[]   NOT NULL,
    names        text[]   NOT NULL,
    trip_count   integer  NOT NULL,
    shape_id     text,
    headsign     text
);
CREATE INDEX trip_patterns_route_id_idx ON gtfs.trip_patterns (route_id);
--rollback DROP TABLE gtfs.trip_patterns;

--changeset gdamiens:gtfs-trip-patterns-fill
--comment: Fill trip_patterns for the GTFS already loaded, the next imports rebuild it
INSERT INTO gtfs.trip_patterns (route_id, direction_id, stops, names, trip_count, shape_id, headsign)
WITH seq AS (
    SELECT t.route_id, t.trip_id, t.direction_id, t.shape_id, t.trip_headsign,
           array_agg(q.parent_station ORDER BY st.stop_sequence) AS stops,
           array_agg(q.stop_name ORDER BY st.stop_sequence) AS names
    FROM gtfs.trips t
    JOIN gtfs.stop_times st ON st.trip_id = t.trip_id
    JOIN gtfs.stops q ON q.stop_id = st.stop_id
    GROUP BY t.route_id, t.trip_id, t.direction_id, t.shape_id, t.trip_headsign
)
SELECT route_id, coalesce(direction_id, 0), stops, names, count(*)::int,
       mode() WITHIN GROUP (ORDER BY shape_id), mode() WITHIN GROUP (ORDER BY trip_headsign)
FROM seq
GROUP BY route_id, coalesce(direction_id, 0), stops, names;
