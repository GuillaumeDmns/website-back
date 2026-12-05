--liquibase formatted sql

--changeset gdamiens:distinct-paths splitStatements:false
--comment: The paths of a line without their parts already drawn by another one, longest first (see gtfs.line_paths)
CREATE FUNCTION public.distinct_paths(paths geometry[], margin double precision, min_length double precision)
RETURNS SETOF geometry
LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE
    path geometry;
    part geometry;
    kept geometry;
BEGIN
    FOREACH path IN ARRAY paths LOOP
        part := CASE WHEN kept IS NULL THEN path ELSE ST_Difference(path, ST_Buffer(kept, margin)) END;
        IF NOT ST_IsEmpty(part) AND ST_Length(part) >= min_length THEN
            RETURN NEXT part;
            kept := CASE WHEN kept IS NULL THEN part ELSE ST_Union(kept, part) END;
        END IF;
    END LOOP;
END
$$;
--rollback DROP FUNCTION public.distinct_paths(geometry[], double precision, double precision);

--changeset gdamiens:gtfs-line-paths
--comment: What a map draws of each line, built at each GTFS import (gtfs/post_load.sql): its shapes simplified (about 5 m), each without what a longer one draws already (30 m around it: both ways, short turns, a branch's trunk)
CREATE TABLE gtfs.line_paths (
    route_id   text     NOT NULL,
    route_type integer  NOT NULL,
    geom       geometry NOT NULL
);
CREATE INDEX line_paths_geom_idx ON gtfs.line_paths USING gist (geom);
CREATE INDEX line_paths_route_type_idx ON gtfs.line_paths (route_type);
--rollback DROP TABLE gtfs.line_paths;

--changeset gdamiens:gtfs-line-paths-fill
--comment: Fill line_paths for the GTFS already loaded, the next imports rebuild it
INSERT INTO gtfs.line_paths (route_id, route_type, geom)
SELECT r.route_id, r.route_type, p.geom
FROM gtfs.routes r
CROSS JOIN LATERAL public.distinct_paths(ARRAY(
    SELECT ST_Simplify(s.geom, 0.00005)
    FROM gtfs.shapes s
    WHERE s.shape_id IN (SELECT t.shape_id FROM gtfs.trips t WHERE t.route_id = r.route_id)
    ORDER BY ST_Length(s.geom) DESC, s.shape_id), 0.0003, 0.001) AS p(geom);
