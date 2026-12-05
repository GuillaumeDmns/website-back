package com.gdamiens.website.supervision;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Whether what the service depends on answered, hour by hour ({@code availability_hourly}, kept {@link #DAYS} days):
 * the monitored sites, checked every minute ({@code site:<url>}), and each PRIM API at each call ({@code prim:<API>}):
 * checks, failures (no answer, a 5xx, PRIM's 429; for a site, also no answer or a 5xx), total and longest time. Counted
 * in memory and added to the database every minute and at shutdown.
 */
@Component
public class Availability {

    private static final Logger log = LoggerFactory.getLogger(Availability.class);

    static final int DAYS = 90;

    public static final String SITE = "site:";

    public static final String PRIM = "prim:";

    /**
     * @param target {@code site:https://guillaumedamiens.com/} or {@code prim:STOP_MONITORING}
     */
    public record HourCount(Instant hour, String target, int checks, int failures, long totalMillis, int maxMillis) {
    }

    private record Key(Instant hour, String target) {
    }

    private static final class Counter {
        int checks;
        int failures;
        long totalMillis;
        int maxMillis;

        void add(int checks, int failures, long totalMillis, int maxMillis) {
            this.checks += checks;
            this.failures += failures;
            this.totalMillis += totalMillis;
            this.maxMillis = Math.max(this.maxMillis, maxMillis);
        }
    }

    private final NamedParameterJdbcTemplate jdbc;

    private final Clock clock;

    private final ConcurrentHashMap<Key, Counter> pending = new ConcurrentHashMap<>();

    public Availability(NamedParameterJdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** [target] answered ([ok]) or not, in [millis] */
    public void record(String target, boolean ok, long millis) {
        Key key = new Key(clock.instant().truncatedTo(ChronoUnit.HOURS), target);
        int time = (int) Math.min(Integer.MAX_VALUE, Math.max(0, millis));
        pending.compute(key, (k, counter) -> {
            Counter current = counter == null ? new Counter() : counter;
            current.add(1, ok ? 0 : 1, time, time);
            return current;
        });
    }

    @Scheduled(initialDelay = 60, fixedDelay = 60, timeUnit = TimeUnit.SECONDS)
    @PreDestroy
    public synchronized void flush() {
        for (Key key : List.copyOf(pending.keySet())) {
            Counter counter = pending.remove(key);
            if (counter == null) {
                continue;
            }
            try {
                jdbc.update("""
                        INSERT INTO public.availability_hourly (hour, target, checks, failures, total_millis, max_millis)
                        VALUES (:hour, :target, :checks, :failures, :total, :max)
                        ON CONFLICT (hour, target) DO UPDATE SET checks = availability_hourly.checks + EXCLUDED.checks,
                          failures = availability_hourly.failures + EXCLUDED.failures,
                          total_millis = availability_hourly.total_millis + EXCLUDED.total_millis,
                          max_millis = GREATEST(availability_hourly.max_millis, EXCLUDED.max_millis)""",
                    new MapSqlParameterSource().addValue("hour", Timestamp.from(key.hour())).addValue("target", key.target())
                        .addValue("checks", counter.checks).addValue("failures", counter.failures).addValue("total", counter.totalMillis)
                        .addValue("max", counter.maxMillis));
            } catch (DataAccessException e) {
                pending.merge(key, counter, (current, failed) -> {
                    current.add(failed.checks, failed.failures, failed.totalMillis, failed.maxMillis);
                    return current;
                });
                log.warn("Availability counts not saved: {}", e.getMessage());
                return;
            }
        }
    }

    /** Drops the hours older than {@link #DAYS} days, every night */
    @Scheduled(cron = "0 20 0 * * *", zone = "Europe/Paris")
    public void forgetOldHours() {
        jdbc.update("DELETE FROM public.availability_hourly WHERE hour < :oldest",
            new MapSqlParameterSource("oldest", Timestamp.from(clock.instant().minus(Duration.ofDays(DAYS)))));
    }

    /** The hours since [since], the counts not saved yet included */
    public List<HourCount> since(Instant since) {
        flush();
        return jdbc.query("""
                SELECT hour, target, checks, failures, total_millis, max_millis FROM public.availability_hourly
                WHERE hour >= :since ORDER BY hour, target""",
            new MapSqlParameterSource("since", Timestamp.from(since.truncatedTo(ChronoUnit.HOURS))),
            (rs, row) -> new HourCount(rs.getTimestamp(1).toInstant(), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getLong(5),
                rs.getInt(6)));
    }
}
