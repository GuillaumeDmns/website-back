package com.gdamiens.website.repository;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Read-only queries on the {@code gtfs} schema for the mobility (v2) endpoints. Stop areas are GTFS parent stations
 * ({@code location_type = 1}); every quay ({@code location_type = 0}) has one.
 */
@Repository
public class NetworkRepository {

    public record RouteRow(String routeId, String shortName, String longName, Short type, String color, String textColor, String agencyName) {}

    public record StopAreaRow(String id, String name, double lat, double lon, Integer distance) {}

    public record ServedStopAreaRow(String id, String name, double lat, double lon, List<String> routeIds) {}

    public record QuayRow(String id, String name, double lat, double lon, String platformCode, Short wheelchairBoarding, List<String> routeIds) {}

    public record ConnectionRow(String id, String name, Integer minTransferSeconds) {}

    public record EntranceRow(String id, String code, String name, double lat, double lon, Short wheelchairBoarding) {}

    /**
     * A stop of a trip pattern: its stop area and the name of the quay served there (two quays of a stop area in a row
     * have their own names: the 277's "Nanterre - Université RER" and "Nanterre - Université RER - Gascogne")
     */
    public record PatternStop(String stopAreaId, String name) {}

    public record TripPatternRow(int directionId, List<PatternStop> stops, int tripCount, String shapeId, String headsign) {

        public List<String> stopAreaIds() {
            return stops.stream().map(PatternStop::stopAreaId).toList();
        }
    }

    public record ScheduledDepartureRow(String routeId, String headsign, LocalDate serviceDate, int departureSeconds) {}

    public record TimetableRow(Short directionId, int departureSeconds, String headsign, String terminusId, String terminus) {}

    /**
     * [quayId]: the boarding quay; [detour]: an earlier pass of a trip that comes back to the boarding stop area
     * before the alighting one (a loop: nobody boards there for that ride); [stops]: where the trip stops from the
     * boarding stop area to the alighting one, both included (empty unless asked)
     */
    public record ScheduledRideRow(String headsign, String tripShortName, String terminus, LocalDate serviceDate, int departureSeconds, int arrivalSeconds,
                                   String quayId, boolean detour, List<RideStopRow> stops) {}

    /**
     * A stop of a scheduled ride: its quay's name and position, its time (seconds of the service day, null when not
     * given). The quay's name, as Navitia's journeys give it, not its stop area's: two stops of a stop area in a row keep
     * their own ("Gare Saint-Lazare - Budapest" then "Gare Saint-Lazare - Havre" for the bus 21).
     */
    public record RideStopRow(String name, double lat, double lon, Integer seconds) {}

    /** A call of a trip at a stop area, in the order of the trip; [pickup]: passengers can board there */
    public record TripCallRow(String tripId, String stopAreaId, int departureSeconds, boolean pickup) {}

    /** A call of a trip where it stops (boarding or alighting), in the order of the trip; [number]: its short name (SNCF train number) */
    public record ScheduledCallRow(String tripId, String number, String stopAreaId, int arrivalSeconds, int departureSeconds) {}

    private static final String STOP_AREA_COLUMNS = "p.stop_id, p.stop_name, p.stop_lat, p.stop_lon";

    /** Query {@code days} of {@link #SERVICE_DAYS}: the GTFS day {@code :today} alone, from {@code :from} to {@code :to} seconds */
    private static final String ONE_DAY = """
                  SELECT CAST(:today AS date) AS service_date, make_interval(secs => :from) AS lo, make_interval(secs => :to) AS hi
        """;

    /**
     * Query {@code days} of {@link #SERVICE_DAYS}: {@code :today} and the day before, whose trips may still run after
     * midnight, with the window {@code :from}..{@code :to} seconds after midnight of today expressed on each; the day
     * after too, whose calendar has most of the trains leaving after midnight, only when the window goes that far
     */
    private static final String DAYS_AROUND = ONE_DAY + """
                  UNION ALL
                  SELECT CAST(:today AS date) - 1, make_interval(secs => :from + 86400), make_interval(secs => :to + 86400)
                  UNION ALL
                  SELECT CAST(:today AS date) + 1, make_interval(secs => :from - 86400), make_interval(secs => :to - 86400)
                  WHERE :to > 86400
        """;

    /**
     * CTEs {@code days} ({@link #ONE_DAY} or {@link #DAYS_AROUND}) and {@code active} (services running on each of them,
     * calendar and exceptions), for the queries of upcoming trips
     */
    private static final String SERVICE_DAYS = """
                WITH days AS (
        %s
                ),
                active AS (
                  SELECT d.service_date, c.service_id
                  FROM days d JOIN gtfs.calendar c ON d.service_date BETWEEN c.start_date AND c.end_date
                   AND (ARRAY[c.monday, c.tuesday, c.wednesday, c.thursday, c.friday, c.saturday, c.sunday])[extract(isodow FROM d.service_date)::int]
                  UNION
                  SELECT cd.date, cd.service_id FROM gtfs.calendar_dates cd JOIN days d ON d.service_date = cd.date WHERE cd.exception_type = 1
                  EXCEPT
                  SELECT cd.date, cd.service_id FROM gtfs.calendar_dates cd JOIN days d ON d.service_date = cd.date WHERE cd.exception_type = 2
                ),
        """;

    /** CTE {@code active}: services running on the service day {@code :date} (calendar and exceptions) */
    private static final String ACTIVE_ON_DATE = """
                WITH active AS (
                  SELECT c.service_id FROM gtfs.calendar c
                  WHERE CAST(:date AS date) BETWEEN c.start_date AND c.end_date
                    AND (ARRAY[c.monday, c.tuesday, c.wednesday, c.thursday, c.friday, c.saturday, c.sunday])[extract(isodow FROM CAST(:date AS date))::int]
                  UNION
                  SELECT service_id FROM gtfs.calendar_dates WHERE date = :date AND exception_type = 1
                  EXCEPT
                  SELECT service_id FROM gtfs.calendar_dates WHERE date = :date AND exception_type = 2
                ),
        """;

    /**
     * A trip's stop times, for {@code CROSS JOIN LATERAL (%s) st} after the trips of a route and day: read by the stop
     * times' key, trip by trip. A plain join lets PostgreSQL scan all of them (12 million rows, more than the memory of
     * the server: a second or more), since it thinks a few hundred trips have a quarter of a million stop times;
     * {@code OFFSET 0} keeps it from turning the subquery back into that join. The estimate stays far above the real
     * cost, which would make it compile the query first (JIT, about 300 ms): the queries using it turn JIT off.
     */
    private static final String TRIP_STOP_TIMES = "SELECT * FROM gtfs.stop_times s WHERE s.trip_id = t.trip_id OFFSET 0";

    private final NamedParameterJdbcTemplate jdbc;

    public NetworkRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<RouteRow> findAllRoutes() {
        return jdbc.query("""
                SELECT r.route_id, r.route_short_name, r.route_long_name, r.route_type, r.route_color, r.route_text_color, a.agency_name
                FROM gtfs.routes r LEFT JOIN gtfs.agency a ON a.agency_id = r.agency_id""",
            (rs, i) -> new RouteRow(rs.getString(1), rs.getString(2), rs.getString(3), getShort(rs, 4),
                rs.getString(5), rs.getString(6), rs.getString(7)));
    }

    /**
     * Stop areas within {@code radius} meters, closest first. The GiST index gives the closest candidates, then the
     * exact distance filters them.
     */
    public List<StopAreaRow> findNearbyStopAreas(double lat, double lon, int radius, int limit) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("lat", lat).addValue("lon", lon).addValue("radius", radius)
            .addValue("limit", limit).addValue("candidates", Math.max(limit * 4, 50));

        return jdbc.query("""
                SELECT * FROM (
                  SELECT %s, round(ST_Distance(p.geom::geography, pt.geom::geography))::int AS distance
                  FROM gtfs.stops p, (SELECT ST_SetSRID(ST_MakePoint(:lon, :lat), 4326) AS geom) pt
                  WHERE p.location_type = 1
                  ORDER BY p.geom <-> pt.geom
                  LIMIT :candidates
                ) x
                WHERE x.distance <= :radius
                ORDER BY x.distance
                LIMIT :limit""".formatted(STOP_AREA_COLUMNS),
            params,
            (rs, i) -> new StopAreaRow(rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getDouble(4), rs.getInt(5)));
    }

    /**
     * Stop areas inside a box, at most {@code limit}: the closest to its center when there are more (the GiST index
     * filters the box and orders them)
     */
    public List<StopAreaRow> findStopAreasInBox(double minLat, double minLon, double maxLat, double maxLon, int limit) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("minLat", minLat).addValue("minLon", minLon).addValue("maxLat", maxLat).addValue("maxLon", maxLon)
            .addValue("lat", (minLat + maxLat) / 2).addValue("lon", (minLon + maxLon) / 2).addValue("limit", limit);

        return jdbc.query("""
                SELECT %s
                FROM gtfs.stops p
                WHERE p.location_type = 1 AND p.geom && ST_MakeEnvelope(:minLon, :minLat, :maxLon, :maxLat, 4326)
                ORDER BY p.geom <-> ST_SetSRID(ST_MakePoint(:lon, :lat), 4326)
                LIMIT :limit""".formatted(STOP_AREA_COLUMNS),
            params,
            (rs, i) -> new StopAreaRow(rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getDouble(4), null));
    }

    public Optional<StopAreaRow> findStopArea(String id) {
        return jdbc.query("SELECT %s FROM gtfs.stops p WHERE p.stop_id = :id AND p.location_type = 1".formatted(STOP_AREA_COLUMNS),
                Map.of("id", id),
                (rs, i) -> new StopAreaRow(rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getDouble(4), null))
            .stream().findFirst();
    }

    /**
     * @return every stop area served by at least one line, with its lines (the search index)
     */
    public List<ServedStopAreaRow> findServedStopAreas() {
        return jdbc.query("""
                SELECT p.stop_id, p.stop_name, p.stop_lat, p.stop_lon, array_agg(DISTINCT rs.route_id)
                FROM gtfs.stops p
                JOIN gtfs.stops q ON q.parent_station = p.stop_id
                JOIN gtfs.route_stops rs ON rs.stop_id = q.stop_id
                WHERE p.location_type = 1
                GROUP BY p.stop_id, p.stop_name, p.stop_lat, p.stop_lon""",
            Map.of(),
            (rs, i) -> new ServedStopAreaRow(rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getDouble(4), toList(rs.getArray(5))));
    }

    /**
     * @return every stop area served by a metro, RER, train, tram or cable car line (not by buses alone), with those
     * lines only: the stations the apps' map shows from afar
     */
    public List<ServedStopAreaRow> findStations() {
        return jdbc.query("""
                SELECT p.stop_id, p.stop_name, p.stop_lat, p.stop_lon, array_agg(DISTINCT rs.route_id)
                FROM gtfs.stops p
                JOIN gtfs.stops q ON q.parent_station = p.stop_id
                JOIN gtfs.route_stops rs ON rs.stop_id = q.stop_id
                JOIN gtfs.routes r ON r.route_id = rs.route_id
                WHERE p.location_type = 1 AND r.route_type <> 3
                GROUP BY p.stop_id, p.stop_name, p.stop_lat, p.stop_lon
                ORDER BY p.stop_id""",
            Map.of(),
            (rs, i) -> new ServedStopAreaRow(rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getDouble(4), toList(rs.getArray(5))));
    }

    /**
     * @return route ids serving each stop area
     */
    public Map<String, List<String>> findRouteIdsByStopAreas(Collection<String> stopAreaIds) {
        Map<String, List<String>> result = new HashMap<>();
        if (stopAreaIds.isEmpty()) {
            return result;
        }

        jdbc.query("""
                SELECT q.parent_station, array_agg(DISTINCT rs.route_id)
                FROM gtfs.stops q JOIN gtfs.route_stops rs ON rs.stop_id = q.stop_id
                WHERE q.parent_station IN (:ids)
                GROUP BY q.parent_station""",
            Map.of("ids", stopAreaIds),
            rs -> {
                result.put(rs.getString(1), toList(rs.getArray(2)));
            });
        return result;
    }

    /**
     * @return stop area (parent station) of each quay
     */
    public Map<String, String> findStopAreasOfQuays(Collection<String> quayIds) {
        if (quayIds.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new HashMap<>();
        jdbc.query("SELECT stop_id, parent_station FROM gtfs.stops WHERE stop_id IN (:ids) AND parent_station IS NOT NULL",
            Map.of("ids", quayIds),
            rs -> {
                result.put(rs.getString(1), rs.getString(2));
            });
        return result;
    }

    public List<QuayRow> findQuays(String stopAreaId) {
        return jdbc.query("""
                SELECT q.stop_id, q.stop_name, q.stop_lat, q.stop_lon, q.platform_code, q.wheelchair_boarding,
                       array_remove(array_agg(DISTINCT rs.route_id), NULL)
                FROM gtfs.stops q LEFT JOIN gtfs.route_stops rs ON rs.stop_id = q.stop_id
                WHERE q.parent_station = :id AND q.location_type = 0
                GROUP BY q.stop_id
                ORDER BY q.stop_name, q.platform_code, q.stop_id""",
            Map.of("id", stopAreaId),
            (rs, i) -> new QuayRow(rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getDouble(4), rs.getString(5),
                getShort(rs, 6), toList(rs.getArray(7))));
    }

    /**
     * The stop area's entrances (GTFS {@code location_type} 2), by number: {@code 2} before {@code 10}, unnumbered last.
     */
    public List<EntranceRow> findEntrances(String stopAreaId) {
        return jdbc.query("""
                SELECT stop_id, nullif(stop_code, ''), stop_name, stop_lat, stop_lon, wheelchair_boarding
                FROM gtfs.stops
                WHERE parent_station = :id AND location_type = 2
                ORDER BY nullif(stop_code, '') IS NULL, length(stop_code), stop_code, stop_name, stop_id""",
            Map.of("id", stopAreaId),
            (rs, i) -> new EntranceRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getDouble(4), rs.getDouble(5), getShort(rs, 6)));
    }

    /**
     * Other stop areas linked to this one by a GTFS transfer between their quays.
     */
    public List<ConnectionRow> findConnections(String stopAreaId) {
        return jdbc.query("""
                SELECT tp.stop_id, tp.stop_name, min(t.min_transfer_time)
                FROM gtfs.stops fq
                JOIN gtfs.transfers t ON t.from_stop_id = fq.stop_id
                JOIN gtfs.stops tq ON tq.stop_id = t.to_stop_id
                JOIN gtfs.stops tp ON tp.stop_id = tq.parent_station
                WHERE fq.parent_station = :id AND tp.stop_id <> :id
                GROUP BY tp.stop_id, tp.stop_name
                ORDER BY 3 NULLS LAST, 2""",
            Map.of("id", stopAreaId),
            (rs, i) -> new ConnectionRow(rs.getString(1), rs.getString(2), (Integer) rs.getObject(3)));
    }

    /**
     * Distinct stop sequences followed by the route's trips (stop areas and the names of their quays), with how many
     * trips follow each one.
     * <p>
     * Each trip's quays are read by the stop times' key (a few thousand lookups), never by a join with every stop time:
     * PostgreSQL would scan all of them (12 million rows, more than the memory of the server), a second or more for
     * each line. The trips are grouped by their quays first, then each sequence is named once (stop areas and quay
     * names), and the trips grouped again by those (two quays of a station under the same name are the same stop).
     * The query is estimated far above its real cost, which would make PostgreSQL compile it first (JIT, about
     * 300 ms): not for it.
     */
    @Transactional(readOnly = true)
    public List<TripPatternRow> findTripPatterns(String routeId) {
        jdbc.getJdbcTemplate().execute("SET LOCAL jit = off");
        return jdbc.query("""
                WITH seq AS MATERIALIZED (
                  SELECT coalesce(t.direction_id, 0) AS direction_id, t.shape_id, t.trip_headsign,
                         ARRAY(SELECT st.stop_id FROM gtfs.stop_times st WHERE st.trip_id = t.trip_id ORDER BY st.stop_sequence) AS quays
                  FROM gtfs.trips t
                  WHERE t.route_id = :routeId
                ),
                named AS MATERIALIZED (
                  SELECT d.quays,
                         ARRAY(SELECT q.parent_station FROM unnest(d.quays) WITH ORDINALITY u(id, n)
                               JOIN gtfs.stops q ON q.stop_id = u.id ORDER BY u.n) AS stops,
                         ARRAY(SELECT q.stop_name FROM unnest(d.quays) WITH ORDINALITY u(id, n)
                               JOIN gtfs.stops q ON q.stop_id = u.id ORDER BY u.n) AS names
                  FROM (SELECT DISTINCT quays FROM seq) d
                )
                SELECT s.direction_id, n.stops, n.names, count(*)::int,
                       mode() WITHIN GROUP (ORDER BY s.shape_id), mode() WITHIN GROUP (ORDER BY s.trip_headsign)
                FROM seq s
                JOIN named n ON n.quays = s.quays
                GROUP BY s.direction_id, n.stops, n.names""",
            Map.of("routeId", routeId),
            (rs, i) -> {
                List<String> stopAreaIds = toList(rs.getArray(2));
                List<String> names = toList(rs.getArray(3));
                List<PatternStop> stops = new ArrayList<>(stopAreaIds.size());
                for (int k = 0; k < stopAreaIds.size(); k++) {
                    stops.add(new PatternStop(stopAreaIds.get(k), names.get(k)));
                }
                return new TripPatternRow(rs.getInt(1), stops, rs.getInt(4), rs.getString(5), rs.getString(6));
            });
    }

    public Map<String, StopAreaRow> findStopAreas(Collection<String> ids) {
        Map<String, StopAreaRow> result = new HashMap<>();
        if (ids.isEmpty()) {
            return result;
        }

        jdbc.query("SELECT %s FROM gtfs.stops p WHERE p.stop_id IN (:ids)".formatted(STOP_AREA_COLUMNS),
            Map.of("ids", ids),
            rs -> {
                result.put(rs.getString(1), new StopAreaRow(rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getDouble(4), null));
            });
        return result;
    }

    /**
     * A line's paths on a map ({@code gtfs.line_paths})
     *
     * @param geoJson LineString or MultiLineString
     * @param offset  how far the map draws them from where they run, in line widths to the right of their way (the lines
     *                sharing a stretch side by side)
     */
    public record LinePathRow(String routeId, String geoJson, double offset) {
    }

    /**
     * @return the paths of every line but the buses (metro, RER, train, tram, cable car), the whole network
     */
    public List<LinePathRow> findGuidedLinePaths() {
        // Always in the same order: their ETag changes with them only
        return jdbc.query("SELECT route_id, ST_AsGeoJSON(geom, 5), line_offset FROM gtfs.line_paths WHERE route_type <> 3 ORDER BY route_id, line_offset, 2",
            Map.of(),
            (rs, i) -> new LinePathRow(rs.getString(1), rs.getString(2), rs.getDouble(3)));
    }

    /**
     * @return the paths of the bus lines crossing a box, cut to it
     */
    public List<LinePathRow> findBusPathsInBox(double minLat, double minLon, double maxLat, double maxLon) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("minLat", minLat).addValue("minLon", minLon).addValue("maxLat", maxLat).addValue("maxLon", maxLon);
        return jdbc.query("""
                WITH box AS (SELECT ST_MakeEnvelope(:minLon, :minLat, :maxLon, :maxLat, 4326) AS geom)
                SELECT p.route_id, ST_AsGeoJSON(ST_CollectionExtract(ST_Intersection(p.geom, box.geom), 2), 5), p.line_offset
                FROM gtfs.line_paths p, box
                WHERE p.route_type = 3 AND p.geom && box.geom
                ORDER BY p.route_id""",
            params,
            (rs, i) -> new LinePathRow(rs.getString(1), rs.getString(2), rs.getDouble(3)));
    }

    /**
     * @return the lines drawn through a box, every mode
     */
    public List<String> findRouteIdsInBox(double minLat, double minLon, double maxLat, double maxLon) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("minLat", minLat).addValue("minLon", minLon).addValue("maxLat", maxLat).addValue("maxLon", maxLon);
        return jdbc.queryForList("""
            SELECT DISTINCT p.route_id FROM gtfs.line_paths p
            WHERE ST_Intersects(p.geom, ST_MakeEnvelope(:minLon, :minLat, :maxLon, :maxLat, 4326))""", params, String.class);
    }

    /**
     * @return GeoJSON LineString of each shape, slightly simplified (about 2 m)
     */
    public Map<String, String> findShapesAsGeoJson(Collection<String> shapeIds) {
        Map<String, String> result = new HashMap<>();
        if (shapeIds.isEmpty()) {
            return result;
        }

        jdbc.query("SELECT shape_id, ST_AsGeoJSON(ST_Simplify(geom, 0.00002), 6) FROM gtfs.shapes WHERE shape_id IN (:ids)",
            Map.of("ids", shapeIds),
            rs -> {
                result.put(rs.getString(1), rs.getString(2));
            });
        return result;
    }

    /**
     * Path of a route between two points, cut from the GTFS shape of the route that passes closest to both, in this
     * order (each point within 300 m of the shape).
     *
     * @return GeoJSON LineString, empty if no shape of the route fits
     */
    public Optional<String> findShapeBetween(String routeId, double fromLat, double fromLon, double toLat, double toLon) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("routeId", routeId)
            .addValue("fromLat", fromLat).addValue("fromLon", fromLon)
            .addValue("toLat", toLat).addValue("toLon", toLon);

        return jdbc.query("""
                WITH pts AS (
                  SELECT ST_SetSRID(ST_MakePoint(:fromLon, :fromLat), 4326) AS a, ST_SetSRID(ST_MakePoint(:toLon, :toLat), 4326) AS b
                ),
                route_shapes AS (
                  SELECT DISTINCT shape_id FROM gtfs.trips WHERE route_id = :routeId AND shape_id IS NOT NULL
                ),
                candidates AS (
                  SELECT s.geom,
                         ST_LineLocatePoint(s.geom, pts.a) AS from_fraction,
                         ST_LineLocatePoint(s.geom, pts.b) AS to_fraction,
                         ST_Distance(s.geom::geography, pts.a::geography) + ST_Distance(s.geom::geography, pts.b::geography) AS gap,
                         ST_DWithin(s.geom::geography, pts.a::geography, 300) AND ST_DWithin(s.geom::geography, pts.b::geography, 300) AS close
                  FROM route_shapes JOIN gtfs.shapes s USING (shape_id), pts
                )
                SELECT ST_AsGeoJSON(ST_LineSubstring(geom, from_fraction, to_fraction), 6)
                FROM candidates
                WHERE close AND from_fraction < to_fraction
                ORDER BY gap
                LIMIT 1""",
            params,
            (rs, i) -> rs.getString(1)).stream().findFirst();
    }

    /**
     * Scheduled departures from the stop area's quays between {@code fromSeconds} and {@code toSeconds} after midnight
     * of {@code today} (Europe/Paris). Trips of the previous service day running after midnight are included.
     * Quays are read first so that {@code stop_times} is scanned through its {@code (stop_id, departure_time)} index.
     */
    public List<ScheduledDepartureRow> findScheduledDepartures(String stopAreaId, LocalDate today, int fromSeconds, int toSeconds) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("id", stopAreaId).addValue("today", today)
            .addValue("from", fromSeconds).addValue("to", toSeconds);

        return jdbc.query(SERVICE_DAYS.formatted(DAYS_AROUND) + """
                quays AS MATERIALIZED (
                  SELECT stop_id FROM gtfs.stops WHERE parent_station = :id
                ),
                candidates AS MATERIALIZED (
                  SELECT d.service_date, st.trip_id, st.departure_time, st.stop_headsign
                  FROM days d CROSS JOIN quays qq
                  JOIN LATERAL (
                    SELECT s.trip_id, s.departure_time, s.stop_headsign FROM gtfs.stop_times s
                    WHERE s.stop_id = qq.stop_id AND s.departure_time BETWEEN d.lo AND d.hi AND coalesce(s.pickup_type, 0) <> 1
                  ) st ON true
                )
                SELECT t.route_id, coalesce(c.stop_headsign, t.trip_headsign), c.service_date, extract(epoch FROM c.departure_time)::int
                FROM candidates c
                JOIN gtfs.trips t ON t.trip_id = c.trip_id
                JOIN active a ON a.service_id = t.service_id AND a.service_date = c.service_date
                ORDER BY c.service_date + c.departure_time""",
            params,
            (rs, i) -> new ScheduledDepartureRow(rs.getString(1), rs.getString(2), rs.getObject(3, LocalDate.class), rs.getInt(4)));
    }

    /**
     * Scheduled trips of the route leaving a quay of {@code fromId} between {@code fromSeconds} and {@code toSeconds}
     * after midnight of {@code today} (Europe/Paris, trips of the previous service day included) and stopping
     * further at a quay of {@code toId}, with the times at both, the name of the trip's last stop and the stops in
     * between (a direct train skips some). One ride per arrival: a route serving two
     * quays of a stop area in a row (a bus around a square) leaves from the first one of {@code fromId} and arrives at
     * the first one of {@code toId}; a trip passing [fromId] twice before [toId] (a loop, like the bus 412 at Marcel
     * Maillard) leaves from its last pass, its earlier passes given as {@code detour} rows.
     */
    public List<ScheduledRideRow> findScheduledRides(String routeId, String fromId, String toId, LocalDate today, int fromSeconds, int toSeconds) {
        return findRides(DAYS_AROUND, routeId, fromId, toId, today, fromSeconds, toSeconds, true);
    }

    /** {@link #findScheduledRides} of the whole GTFS day {@code date} (times may go past 24:00), without the stops in between */
    public List<ScheduledRideRow> findRidesOfDay(String routeId, String fromId, String toId, LocalDate date) {
        return findRides(ONE_DAY, routeId, fromId, toId, date, 0, 48 * 3600, false);
    }

    private List<ScheduledRideRow> findRides(String days, String routeId, String fromId, String toId, LocalDate today, int fromSeconds,
                                             int toSeconds, boolean withStops) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("routeId", routeId).addValue("fromId", fromId).addValue("toId", toId).addValue("today", today)
            .addValue("from", fromSeconds).addValue("to", toSeconds);
        // Where it stops (boarding or alighting) from the boarding stop to the alighting one: departure times, the
        // arrival at the last one
        String stopColumns = withStops ? ", stops.names, stops.lats, stops.lons, stops.times" : "";
        String stops = !withStops ? "" : """
                CROSS JOIN LATERAL (
                  SELECT array_agg(q.stop_name ORDER BY s.stop_sequence) AS names,
                         array_agg(q.stop_lat ORDER BY s.stop_sequence) AS lats, array_agg(q.stop_lon ORDER BY s.stop_sequence) AS lons,
                         array_agg(extract(epoch FROM CASE WHEN s.stop_sequence = c.to_sequence THEN coalesce(s.arrival_time, s.departure_time)
                                                           ELSE coalesce(s.departure_time, s.arrival_time) END)::int ORDER BY s.stop_sequence) AS times
                  FROM gtfs.stop_times s JOIN gtfs.stops q ON q.stop_id = s.stop_id
                  WHERE s.trip_id = c.trip_id AND s.stop_sequence BETWEEN c.stop_sequence AND c.to_sequence
                    AND (coalesce(s.pickup_type, 0) <> 1 OR coalesce(s.drop_off_type, 0) <> 1)
                ) stops""";

        return jdbc.query(SERVICE_DAYS.formatted(days) + """
                from_quays AS MATERIALIZED (
                  SELECT stop_id FROM gtfs.stops WHERE parent_station = :fromId
                ),
                to_quays AS MATERIALIZED (
                  SELECT stop_id FROM gtfs.stops WHERE parent_station = :toId
                ),
                candidates AS MATERIALIZED (
                  SELECT d.service_date, st.trip_id, st.departure_time, st.stop_sequence, st.stop_headsign, fq.stop_id AS quay_id
                  FROM days d CROSS JOIN from_quays fq
                  JOIN LATERAL (
                    SELECT s.trip_id, s.departure_time, s.stop_sequence, s.stop_headsign FROM gtfs.stop_times s
                    WHERE s.stop_id = fq.stop_id AND s.departure_time BETWEEN d.lo AND d.hi AND coalesce(s.pickup_type, 0) <> 1
                  ) st ON true
                ),
                -- Each boarding with the first quay of [to] after it (a route serving two of its quays arrives at the first one)
                legs AS MATERIALIZED (
                  SELECT c.service_date, c.trip_id, c.departure_time, c.stop_sequence, c.stop_headsign, c.quay_id, a.arrival_time,
                         a.stop_sequence AS to_sequence,
                         -- The trip comes back to [from] before [to]: it is boarded on that later pass, not here
                         EXISTS (
                           SELECT 1 FROM gtfs.stop_times s
                           WHERE s.trip_id = c.trip_id AND s.stop_sequence > c.stop_sequence AND s.stop_sequence < a.stop_sequence
                             AND s.stop_id IN (SELECT stop_id FROM from_quays) AND coalesce(s.pickup_type, 0) <> 1
                             AND EXISTS (
                               SELECT 1 FROM gtfs.stop_times m
                               WHERE m.trip_id = c.trip_id AND m.stop_sequence > c.stop_sequence AND m.stop_sequence < s.stop_sequence
                                 AND m.stop_id NOT IN (SELECT stop_id FROM from_quays)
                             )
                         ) AS detour
                  FROM candidates c
                  JOIN gtfs.trips t ON t.trip_id = c.trip_id AND t.route_id = :routeId
                  JOIN active ac ON ac.service_id = t.service_id AND ac.service_date = c.service_date
                  JOIN LATERAL (
                    SELECT s.arrival_time, s.stop_sequence FROM gtfs.stop_times s
                    WHERE s.trip_id = c.trip_id AND s.stop_sequence > c.stop_sequence
                      AND s.stop_id IN (SELECT stop_id FROM to_quays) AND coalesce(s.drop_off_type, 0) <> 1
                    ORDER BY s.stop_sequence LIMIT 1
                  ) a ON true
                ),
                -- One boarding per pass: two quays of [from] in a row are one pass, boarded at the first one (like the
                -- stop's departures keep the first)
                rides AS MATERIALIZED (
                  SELECT * FROM legs l
                  WHERE NOT EXISTS (
                    SELECT 1 FROM gtfs.stop_times s
                    WHERE s.trip_id = l.trip_id AND s.stop_sequence = (
                      SELECT max(b.stop_sequence) FROM gtfs.stop_times b WHERE b.trip_id = l.trip_id AND b.stop_sequence < l.stop_sequence
                    ) AND s.stop_id IN (SELECT stop_id FROM from_quays) AND coalesce(s.pickup_type, 0) <> 1
                  )
                )
                SELECT DISTINCT coalesce(c.stop_headsign, t.trip_headsign), t.trip_short_name, last.name, c.service_date,
                       extract(epoch FROM c.departure_time)::int, extract(epoch FROM c.arrival_time)::int, c.quay_id, c.detour%s
                FROM rides c
                JOIN gtfs.trips t ON t.trip_id = c.trip_id
                CROSS JOIN LATERAL (
                  SELECT coalesce(p.stop_name, q.stop_name) AS name
                  FROM gtfs.stop_times l JOIN gtfs.stops q ON q.stop_id = l.stop_id LEFT JOIN gtfs.stops p ON p.stop_id = q.parent_station
                  WHERE l.trip_id = c.trip_id ORDER BY l.stop_sequence DESC LIMIT 1
                ) last
                %s
                ORDER BY 4, 5""".formatted(stopColumns, stops),
            params,
            (rs, i) -> new ScheduledRideRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getObject(4, LocalDate.class), rs.getInt(5), rs.getInt(6),
                rs.getString(7), rs.getBoolean(8), withStops ? rideStops(rs) : List.of()));
    }

    /** Stops of a ride from the arrays of the columns 9 to 12 (names, latitudes, longitudes, times) */
    private static List<RideStopRow> rideStops(ResultSet rs) throws SQLException {
        String[] names = (String[]) rs.getArray(9).getArray();
        Double[] lats = (Double[]) rs.getArray(10).getArray();
        Double[] lons = (Double[]) rs.getArray(11).getArray();
        Integer[] times = (Integer[]) rs.getArray(12).getArray();
        List<RideStopRow> stops = new ArrayList<>(names.length);
        for (int k = 0; k < names.length; k++) {
            stops.add(new RideStopRow(names[k], lats[k], lons[k], times[k]));
        }
        return stops;
    }

    /**
     * Scheduled departures of a route from the stop area's quays over the service day {@code date} (times may go past
     * 24:00), with the trip's direction, headsign and last stop
     */
    public List<TimetableRow> findTimetable(String stopAreaId, String routeId, LocalDate date) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("id", stopAreaId).addValue("routeId", routeId).addValue("date", date);

        return jdbc.query(ACTIVE_ON_DATE + """
                trips AS MATERIALIZED (
                  SELECT t.trip_id, t.direction_id, t.trip_headsign FROM gtfs.trips t JOIN active a ON a.service_id = t.service_id
                  WHERE t.route_id = :routeId
                )
                SELECT DISTINCT t.direction_id, extract(epoch FROM st.departure_time)::int, coalesce(st.stop_headsign, t.trip_headsign),
                       last.id, last.name
                FROM trips t
                JOIN gtfs.stop_times st ON st.trip_id = t.trip_id AND coalesce(st.pickup_type, 0) <> 1
                JOIN gtfs.stops q ON q.stop_id = st.stop_id AND q.parent_station = :id
                CROSS JOIN LATERAL (
                  SELECT coalesce(p.stop_id, lq.stop_id) AS id, coalesce(p.stop_name, lq.stop_name) AS name
                  FROM gtfs.stop_times l JOIN gtfs.stops lq ON lq.stop_id = l.stop_id LEFT JOIN gtfs.stops p ON p.stop_id = lq.parent_station
                  WHERE l.trip_id = t.trip_id ORDER BY l.stop_sequence DESC LIMIT 1
                ) last
                ORDER BY 2""",
            params,
            (rs, i) -> new TimetableRow(getShort(rs, 1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5)));
    }

    /** A {@link TimetableRow} of a route on a service day */
    public record StopTimetableRow(LocalDate date, String routeId, TimetableRow row) {}

    /**
     * {@link #findTimetable} of every route of the stop area, over {@code days} service days from {@code date}. Most of
     * the work is reading the stop's calls, of every route and day whatever is asked: done once here, instead of once per
     * route and day.
     */
    @Transactional(readOnly = true)
    public List<StopTimetableRow> findTimetables(String stopAreaId, LocalDate date, int days) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("id", stopAreaId).addValue("date", date).addValue("last", date.plusDays(days - 1L));
        jdbc.getJdbcTemplate().execute("SET LOCAL jit = off");

        return jdbc.query("""
                WITH days AS (
                  SELECT d::date AS date FROM generate_series(CAST(:date AS date), CAST(:last AS date), interval '1 day') d
                ), active AS (
                  SELECT d.date, c.service_id FROM days d JOIN gtfs.calendar c ON d.date BETWEEN c.start_date AND c.end_date
                    AND (ARRAY[c.monday, c.tuesday, c.wednesday, c.thursday, c.friday, c.saturday, c.sunday])[extract(isodow FROM d.date)::int]
                  UNION
                  SELECT date, service_id FROM gtfs.calendar_dates WHERE date BETWEEN :date AND :last AND exception_type = 1
                  EXCEPT
                  SELECT date, service_id FROM gtfs.calendar_dates WHERE date BETWEEN :date AND :last AND exception_type = 2
                ), calls AS MATERIALIZED (
                  SELECT a.date, t.route_id, t.trip_id, t.direction_id, extract(epoch FROM st.departure_time)::int AS departure,
                         coalesce(st.stop_headsign, t.trip_headsign) AS headsign
                  FROM gtfs.stops q
                  JOIN gtfs.stop_times st ON st.stop_id = q.stop_id AND coalesce(st.pickup_type, 0) <> 1
                  JOIN gtfs.trips t ON t.trip_id = st.trip_id
                  JOIN active a ON a.service_id = t.service_id
                  WHERE q.parent_station = :id
                ), termini AS MATERIALIZED (
                  SELECT trips.trip_id, last.id, last.name
                  FROM (SELECT DISTINCT trip_id FROM calls) trips
                  CROSS JOIN LATERAL (
                    SELECT coalesce(p.stop_id, lq.stop_id) AS id, coalesce(p.stop_name, lq.stop_name) AS name
                    FROM gtfs.stop_times l JOIN gtfs.stops lq ON lq.stop_id = l.stop_id LEFT JOIN gtfs.stops p ON p.stop_id = lq.parent_station
                    WHERE l.trip_id = trips.trip_id ORDER BY l.stop_sequence DESC LIMIT 1
                  ) last
                )
                SELECT DISTINCT c.date, c.route_id, c.direction_id, c.departure, c.headsign, last.id, last.name
                FROM calls c JOIN termini last ON last.trip_id = c.trip_id
                ORDER BY c.departure""",
            params,
            (rs, i) -> new StopTimetableRow(rs.getObject(1, LocalDate.class), rs.getString(2),
                new TimetableRow(getShort(rs, 3), rs.getInt(4), rs.getString(5), rs.getString(6), rs.getString(7))));
    }

    /**
     * Every call of the route's trips running on the service day {@code date} (times may go past 24:00), at their
     * stop areas, trip by trip in the order of each trip
     */
    @Transactional(readOnly = true)
    public List<TripCallRow> findTripCalls(String routeId, LocalDate date) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("routeId", routeId).addValue("date", date);
        jdbc.getJdbcTemplate().execute("SET LOCAL jit = off");

        return jdbc.query(ACTIVE_ON_DATE + """
                trips AS MATERIALIZED (
                  SELECT t.trip_id FROM gtfs.trips t JOIN active a ON a.service_id = t.service_id WHERE t.route_id = :routeId
                )
                SELECT st.trip_id, coalesce(q.parent_station, q.stop_id), extract(epoch FROM st.departure_time)::int,
                       coalesce(st.pickup_type, 0) <> 1
                FROM trips t
                CROSS JOIN LATERAL (%s) st
                JOIN gtfs.stops q ON q.stop_id = st.stop_id
                ORDER BY st.trip_id, st.stop_sequence""".formatted(TRIP_STOP_TIMES),
            params,
            (rs, i) -> new TripCallRow(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getBoolean(4)));
    }

    /**
     * Calls of the route's trips running on the service day {@code date} where they stop (times may go past 24:00), at
     * their stop areas, trip by trip in the order of each trip
     */
    @Transactional(readOnly = true)
    public List<ScheduledCallRow> findScheduledCalls(String routeId, LocalDate date) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("routeId", routeId).addValue("date", date);
        jdbc.getJdbcTemplate().execute("SET LOCAL jit = off");

        return jdbc.query(ACTIVE_ON_DATE + """
                trips AS MATERIALIZED (
                  SELECT t.trip_id, t.trip_short_name FROM gtfs.trips t JOIN active a ON a.service_id = t.service_id WHERE t.route_id = :routeId
                )
                SELECT t.trip_id, t.trip_short_name, coalesce(q.parent_station, q.stop_id),
                       extract(epoch FROM coalesce(st.arrival_time, st.departure_time))::int,
                       extract(epoch FROM coalesce(st.departure_time, st.arrival_time))::int
                FROM trips t
                CROSS JOIN LATERAL (%s) st
                JOIN gtfs.stops q ON q.stop_id = st.stop_id
                WHERE coalesce(st.pickup_type, 0) <> 1 OR coalesce(st.drop_off_type, 0) <> 1
                ORDER BY st.trip_id, st.stop_sequence""".formatted(TRIP_STOP_TIMES),
            params,
            (rs, i) -> new ScheduledCallRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getInt(5)));
    }

    private static Short getShort(ResultSet rs, int column) throws SQLException {
        short value = rs.getShort(column);
        return rs.wasNull() ? null : value;
    }

    private static List<String> toList(Array array) throws SQLException {
        return array == null ? List.of() : Arrays.asList((String[]) array.getArray());
    }
}
