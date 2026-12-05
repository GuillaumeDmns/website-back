-- Exécuté après les COPY, avant la copie des clés et index depuis gtfs.

INSERT INTO gtfs_new.shapes (shape_id, geom)
SELECT shape_id,
       ST_MakeLine(ST_SetSRID(ST_MakePoint(shape_pt_lon, shape_pt_lat), 4326) ORDER BY shape_pt_sequence)
FROM gtfs_new.shape_points
GROUP BY shape_id;

-- Les points bruts ne servent qu'à construire shapes : la table reste vide pour être clonée au prochain import
TRUNCATE gtfs_new.shape_points;

INSERT INTO gtfs_new.route_stops (route_id, stop_id)
SELECT DISTINCT t.route_id, st.stop_id
FROM gtfs_new.stop_times st
JOIN gtfs_new.trips t ON t.trip_id = st.trip_id;

-- Ce qu'une carte dessine de chaque ligne : ses tracés simplifiés (environ 5 m), chacun sans ce qu'un plus long dessine
-- déjà à 30 m près (les deux sens, les services partiels, le tronc commun des branches)
INSERT INTO gtfs_new.line_paths (route_id, route_type, geom)
SELECT r.route_id, r.route_type, p.geom
FROM gtfs_new.routes r
CROSS JOIN LATERAL public.distinct_paths(ARRAY(
    SELECT ST_Simplify(s.geom, 0.00005)
    FROM gtfs_new.shapes s
    WHERE s.shape_id IN (SELECT t.shape_id FROM gtfs_new.trips t WHERE t.route_id = r.route_id)
    ORDER BY ST_Length(s.geom) DESC, s.shape_id), 0.0003, 0.001) AS p(geom);

-- Les suites d'arrêts distinctes des voyages de chaque ligne : la page d'une ligne les lit au lieu de parcourir tous
-- les horaires (12 millions de lignes, une seconde ou plus par ligne)
INSERT INTO gtfs_new.trip_patterns (route_id, direction_id, stops, names, trip_count, shape_id, headsign)
WITH seq AS (
    SELECT t.route_id, t.trip_id, t.direction_id, t.shape_id, t.trip_headsign,
           array_agg(q.parent_station ORDER BY st.stop_sequence) AS stops,
           array_agg(q.stop_name ORDER BY st.stop_sequence) AS names
    FROM gtfs_new.trips t
    JOIN gtfs_new.stop_times st ON st.trip_id = t.trip_id
    JOIN gtfs_new.stops q ON q.stop_id = st.stop_id
    GROUP BY t.route_id, t.trip_id, t.direction_id, t.shape_id, t.trip_headsign
)
SELECT route_id, coalesce(direction_id, 0), stops, names, count(*)::int,
       mode() WITHIN GROUP (ORDER BY shape_id), mode() WITHIN GROUP (ORDER BY trip_headsign)
FROM seq
GROUP BY route_id, coalesce(direction_id, 0), stops, names;
