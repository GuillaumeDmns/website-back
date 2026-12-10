--liquibase formatted sql

--changeset gdamiens:rail-traces
--comment: IDFM's traces of the rail network (open data "Tracés du réseau de transport ferré d'Île-de-France"): one row per section of a line, between two of its stations or a station and a fork, with the dataset's version; what the maps draw of the metro, RER, train, tram and cable car lines (gtfs/guided_paths.sql)
CREATE TABLE public.rail_trace (
    route_id text                       NOT NULL,
    geom     geometry(LineString, 4326) NOT NULL,
    version  timestamptz                NOT NULL
);
CREATE INDEX rail_trace_route_id_idx ON public.rail_trace (route_id);
--rollback DROP TABLE public.rail_trace;

--changeset gdamiens:line-paths-offset
--comment: How far a map draws a path from its line, in line widths to the right of its way: the lines sharing a stretch side by side (0 for the others)
ALTER TABLE gtfs.line_paths ADD COLUMN line_offset double precision NOT NULL DEFAULT 0;
--rollback ALTER TABLE gtfs.line_paths DROP COLUMN line_offset;
