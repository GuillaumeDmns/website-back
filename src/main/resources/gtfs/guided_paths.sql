-- What a map draws of the metro, RER, train, tram, cable car and funicular lines ({schema}.line_paths, route_type <> 3),
-- run in one transaction after each GTFS import (on gtfs_new, after post_load.sql) and after each import of IDFM's
-- rail traces (on gtfs, in place: repository/GuidedPaths):
-- - IDFM's traces of the rail network (public.rail_trace) where they fit: always for a train line (route_type 2: the
--   GTFS puts a train's stop in the middle of its station, up to 150 m from the tracks, and a section the traces lack
--   is left out and told by an alert), for another line only when every stop of it lies within 75 m of them (they miss
--   the cable car C1's stations by 90 m)
-- - a stretch several lines draw (the same vertices in the traces) once per line, side by side: each line's offset,
--   in line widths to the right of the stretch, the stretch turned away from the middle of Paris so that a corridor
--   keeps its lines in the same order all along
-- - the other lines: their GTFS shapes merged (both ways and every branch drawn once, joined where they meet)

DELETE FROM {schema}.line_paths WHERE route_type <> 3;

-- The lines drawn: not the buses (post_load.sql), nor the TER (some thirty lines in the same grey running far out of the
-- region over the Transilien's tracks, which the maps leave out: drawn, they would push the lines they run beside aside).
-- Temporary tables, dropped at the end of the transaction
CREATE TEMPORARY TABLE guided_routes ON COMMIT DROP AS
SELECT r.route_id, r.route_type, r.route_short_name
FROM {schema}.routes r
LEFT JOIN {schema}.agency a ON a.agency_id = r.agency_id
WHERE r.route_type <> 3
  AND (r.route_type <> 2 OR coalesce(a.agency_name, '') <> 'TER');

CREATE TEMPORARY TABLE traced_routes ON COMMIT DROP AS
SELECT r.route_id, r.route_type, r.route_short_name
FROM guided_routes r
WHERE EXISTS (SELECT 1 FROM public.rail_trace t WHERE t.route_id = r.route_id)
  AND (r.route_type = 2 OR NOT EXISTS (
      SELECT 1
      FROM {schema}.route_stops rs
      JOIN {schema}.stops s ON s.stop_id = rs.stop_id
      WHERE rs.route_id = r.route_id
        AND NOT EXISTS (SELECT 1 FROM public.rail_trace t
                        WHERE t.route_id = r.route_id AND ST_DWithin(t.geom::geography, s.geom::geography, 75))));

INSERT INTO {schema}.line_paths (route_id, route_type, line_offset, geom)
WITH segment AS (
    -- The traces' stretches between two vertices
    SELECT t.route_id, d.geom
    FROM public.rail_trace t
    JOIN traced_routes USING (route_id)
    CROSS JOIN LATERAL ST_DumpSegments(ST_SnapToGrid(t.geom, 0.0000001)) AS d
),
oriented AS (
    -- Each the same way whichever line drew it
    SELECT route_id,
           CASE WHEN ST_X(ST_StartPoint(geom)) < ST_X(ST_EndPoint(geom))
                  OR (ST_X(ST_StartPoint(geom)) = ST_X(ST_EndPoint(geom)) AND ST_Y(ST_StartPoint(geom)) <= ST_Y(ST_EndPoint(geom)))
                THEN geom ELSE ST_Reverse(geom) END AS geom
    FROM segment
    WHERE NOT ST_Equals(ST_StartPoint(geom), ST_EndPoint(geom))
),
shared AS (
    -- The lines drawing each
    SELECT array_agg(DISTINCT route_id ORDER BY route_id) AS routes, any_value(geom) AS geom
    FROM oriented
    GROUP BY ST_AsBinary(geom)
),
stretch AS (
    -- Joined end to end while the same lines draw them
    SELECT routes, (ST_Dump(ST_LineMerge(ST_Collect(geom)))).geom AS geom
    FROM shared
    GROUP BY routes
),
outward AS (
    -- Away from the middle of Paris (Châtelet), about 2 m simplified (its ends kept: the stretches still meet)
    SELECT routes,
           ST_Simplify(CASE WHEN ST_Distance(ST_StartPoint(geom)::geography, paris.center) > ST_Distance(ST_EndPoint(geom)::geography, paris.center)
                            THEN ST_Reverse(geom) ELSE geom END, 0.00002, true) AS geom
    FROM stretch, (SELECT ST_SetSRID(ST_MakePoint(2.3470, 48.8585), 4326)::geography AS center) AS paris
)
-- Its lines from left to right, metro by number, then RER and trains by letter
SELECT line.route_id, line.route_type, (line.n - 1) - (cardinality(o.routes) - 1) / 2.0, o.geom
FROM outward o
CROSS JOIN LATERAL (
    SELECT tr.route_id, tr.route_type,
           row_number() OVER (ORDER BY substring(tr.route_short_name FROM '^[0-9]+')::int NULLS LAST, tr.route_short_name, tr.route_id) AS n
    FROM unnest(o.routes) AS u(route_id)
    JOIN traced_routes tr USING (route_id)
) AS line;

-- The other lines: their GTFS shapes merged, about 2 m simplified, each part turned away from the middle of Paris too
INSERT INTO {schema}.line_paths (route_id, route_type, line_offset, geom)
SELECT part.route_id, part.route_type, 0,
       CASE WHEN ST_Distance(ST_StartPoint(part.geom)::geography, paris.center) > ST_Distance(ST_EndPoint(part.geom)::geography, paris.center)
            THEN ST_Reverse(part.geom) ELSE part.geom END
FROM (
    SELECT route_id, route_type, (ST_Dump(merged)).geom AS geom
    FROM (
        SELECT r.route_id, r.route_type,
               ST_Simplify(ST_LineMerge(ST_UnaryUnion(ST_Collect(s.geom), 0.0000001)), 0.00002, true) AS merged
        FROM guided_routes r
        JOIN (SELECT DISTINCT t.route_id, t.shape_id
              FROM {schema}.trips t
              JOIN guided_routes guided ON guided.route_id = t.route_id
              WHERE t.shape_id IS NOT NULL) AS t ON t.route_id = r.route_id
        JOIN {schema}.shapes s ON s.shape_id = t.shape_id
        WHERE NOT EXISTS (SELECT 1 FROM traced_routes tr WHERE tr.route_id = r.route_id)
        GROUP BY r.route_id, r.route_type
    ) AS line
) AS part, (SELECT ST_SetSRID(ST_MakePoint(2.3470, 48.8585), 4326)::geography AS center) AS paris;
