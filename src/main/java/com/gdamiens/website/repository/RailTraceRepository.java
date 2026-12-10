package com.gdamiens.website.repository;

import com.gdamiens.website.client.RailTraceClient.RailTrace;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * IDFM's traces of the rail network ({@code public.rail_trace}, JDBC only) and the lines' paths drawn from them
 * ({@code gtfs.line_paths} but the buses, {@link GuidedPaths})
 */
@Repository
public class RailTraceRepository {

    private final DataSource dataSource;

    private final NamedParameterJdbcTemplate jdbc;

    public RailTraceRepository(DataSource dataSource, NamedParameterJdbcTemplate jdbc) {
        this.dataSource = dataSource;
        this.jdbc = jdbc;
    }

    /**
     * @return version of the traces kept, empty before the first import
     */
    public Optional<Instant> findVersion() {
        Timestamp version = jdbc.queryForObject("SELECT max(version) FROM public.rail_trace", Map.of(), Timestamp.class);
        return Optional.ofNullable(version).map(Timestamp::toInstant);
    }

    /**
     * @return how many sections are kept
     */
    public int count() {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM public.rail_trace", Map.of(), Integer.class);
        return count == null ? 0 : count;
    }

    /**
     * Keeps [traces] of [version] instead of the previous ones and draws the lines again from them, in one transaction:
     * the maps never see the lines half drawn, and a failure keeps the previous traces and paths
     */
    public void replace(List<RailTrace> traces, Instant version) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("DELETE FROM public.rail_trace");
                }
                try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO public.rail_trace (route_id, geom, version) VALUES (?, ST_GeomFromText(?, 4326), ?)")) {
                    Timestamp at = Timestamp.from(version);
                    for (RailTrace trace : traces) {
                        insert.setString(1, trace.routeId());
                        insert.setString(2, wkt(trace.points()));
                        insert.setTimestamp(3, at);
                        insert.addBatch();
                    }
                    insert.executeBatch();
                }
                GuidedPaths.build(connection, "gtfs");
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new DataAccessResourceFailureException("Rail traces not saved: " + e.getMessage(), e);
        }
    }

    static String wkt(List<double[]> points) {
        return points.stream().map(point -> point[0] + " " + point[1]).collect(Collectors.joining(",", "LINESTRING(", ")"));
    }

    /**
     * A stop of a train line far from the line's traces
     *
     * @param meters how far, null when the line has no traces at all
     */
    public record GapRow(String routeId, String stopName, Double meters) {
    }

    /**
     * @return the stops of the train lines (GTFS {@code route_type} 2) more than [meters] from their line's traces, the
     * farthest first in each line; none before the first import of the traces
     */
    public List<GapRow> findGaps(int meters) {
        return jdbc.query("""
                SELECT r.route_id, s.stop_name,
                       (SELECT min(ST_Distance(t.geom::geography, s.geom::geography)) FROM public.rail_trace t WHERE t.route_id = r.route_id)
                FROM gtfs.routes r
                JOIN gtfs.route_stops rs ON rs.route_id = r.route_id
                JOIN gtfs.stops s ON s.stop_id = rs.stop_id
                WHERE r.route_type = 2
                  AND EXISTS (SELECT 1 FROM public.rail_trace)
                  AND NOT EXISTS (SELECT 1 FROM public.rail_trace t
                                  WHERE t.route_id = r.route_id AND ST_DWithin(t.geom::geography, s.geom::geography, :meters))
                ORDER BY r.route_id, 3 DESC NULLS FIRST, s.stop_name""",
            Map.of("meters", meters),
            (rs, i) -> new GapRow(rs.getString(1), rs.getString(2), rs.getObject(3, Double.class)));
    }
}
