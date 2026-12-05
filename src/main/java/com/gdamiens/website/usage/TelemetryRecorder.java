package com.gdamiens.website.usage;

import com.gdamiens.website.utils.ParisTime;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Technical counts the apps send ({@code POST /api/v2/telemetry}), added up per Paris day over every device
 * ({@code telemetry_daily}): features used ({@code feature:go}), errors with the app version and the place in its code
 * ({@code error:0.5.0:StateError@lib/features/go/go_page.dart:120}), timings in buckets
 * ({@code timing:startup:le500}). Nothing says which device or person sent what: a batch only adds to the day's sums.
 * Names are checked and capped, since any caller can send any: at most {@link #MAX_METRICS} metrics a day.
 */
@Component
public class TelemetryRecorder {

    private static final Logger log = LoggerFactory.getLogger(TelemetryRecorder.class);

    static final int MAX_METRICS = 2_000;

    /** Most of one count a batch may add: an app sends every few minutes */
    static final int MAX_COUNT = 1_000;

    static final int MAX_ENTRIES = 50;

    /** Upper edges of the timing buckets, in milliseconds; above the last, {@code more} */
    static final long[] BUCKETS = {100, 250, 500, 1_000, 2_500, 5_000, 10_000};

    static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_.-]{0,39}");

    static final Pattern VERSION = Pattern.compile("[a-z0-9._+-]{1,24}");

    static final Pattern ERROR_KIND = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$<>]{0,59}");

    /** A place in the app's code: a file of its own and a line, never a value */
    static final Pattern ERROR_WHERE = Pattern.compile("[A-Za-z0-9_./-]{1,100}(:\\d{1,6})?");

    /**
     * @param features  times each feature was used ({@code go}, {@code journey})
     * @param errors    errors caught by the app
     * @param timings   durations in milliseconds per measure ({@code startup}), each counted in its bucket
     */
    public record Batch(Map<String, Integer> features, List<ErrorCount> errors, Map<String, List<Long>> timings) {
    }

    /**
     * @param kind  the error's type ({@code StateError}, {@code FlutterError})
     * @param where file and line of the app where it was thrown ({@code lib/features/go/go_page.dart:120})
     */
    public record ErrorCount(String kind, String where, int count) {
    }

    private record Key(LocalDate day, String metric) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    private final Clock clock;

    private final ConcurrentHashMap<Key, AtomicLong> pending = new ConcurrentHashMap<>();

    /** Metrics of each day seen so far, to cap them */
    private final ConcurrentHashMap<LocalDate, Map<String, Boolean>> seen = new ConcurrentHashMap<>();

    public TelemetryRecorder(NamedParameterJdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Adds a batch of [version] (the app's {@code X-App-Version}, null when not sent)
     *
     * @return the counts kept: a wrong name or one past the day's cap is left out
     */
    public int record(String version, Batch batch) {
        LocalDate day = LocalDate.now(clock.withZone(ParisTime.ZONE));
        seen.keySet().removeIf(other -> other.isBefore(day.minusDays(1)));
        int kept = 0;
        if (batch.features() != null) {
            for (Map.Entry<String, Integer> feature : batch.features().entrySet().stream().limit(MAX_ENTRIES).toList()) {
                if (feature.getKey() != null && NAME.matcher(feature.getKey()).matches()) {
                    kept += add(day, "feature:" + feature.getKey(), feature.getValue());
                }
            }
        }
        if (batch.errors() != null) {
            String app = version != null && VERSION.matcher(version).matches() ? version : "unknown";
            for (ErrorCount error : batch.errors().stream().limit(MAX_ENTRIES).toList()) {
                if (error != null && error.kind() != null && ERROR_KIND.matcher(error.kind()).matches()) {
                    String where = error.where() != null && ERROR_WHERE.matcher(error.where()).matches() ? error.where() : "?";
                    kept += add(day, "error:" + app + ":" + error.kind() + "@" + where, error.count());
                }
            }
        }
        if (batch.timings() != null) {
            for (Map.Entry<String, List<Long>> timing : batch.timings().entrySet().stream().limit(MAX_ENTRIES).toList()) {
                if (timing.getKey() == null || !NAME.matcher(timing.getKey()).matches() || timing.getValue() == null) {
                    continue;
                }
                for (Long millis : timing.getValue().stream().limit(MAX_COUNT).toList()) {
                    if (millis != null && millis >= 0) {
                        kept += add(day, "timing:" + timing.getKey() + ":" + bucket(millis), 1);
                    }
                }
            }
        }
        return kept;
    }

    /** {@code le100} ... {@code le10000}, {@code more} */
    static String bucket(long millis) {
        for (long edge : BUCKETS) {
            if (millis <= edge) {
                return "le" + edge;
            }
        }
        return "more";
    }

    private int add(LocalDate day, String metric, Integer count) {
        if (count == null || count <= 0) {
            return 0;
        }
        Map<String, Boolean> metrics = seen.computeIfAbsent(day, d -> new ConcurrentHashMap<>());
        if (!metrics.containsKey(metric) && metrics.size() >= MAX_METRICS) {
            return 0;
        }
        metrics.put(metric, true);
        int kept = Math.min(count, MAX_COUNT);
        pending.computeIfAbsent(new Key(day, metric), key -> new AtomicLong()).addAndGet(kept);
        return kept;
    }

    @Scheduled(initialDelay = 60, fixedDelay = 60, timeUnit = TimeUnit.SECONDS)
    @PreDestroy
    public synchronized void flush() {
        for (Key key : List.copyOf(pending.keySet())) {
            AtomicLong counter = pending.remove(key);
            long count = counter == null ? 0 : counter.get();
            if (count == 0) {
                continue;
            }
            try {
                jdbc.update("""
                        INSERT INTO public.telemetry_daily (day, metric, count) VALUES (:day, :metric, :count)
                        ON CONFLICT (day, metric) DO UPDATE SET count = telemetry_daily.count + EXCLUDED.count""",
                    new MapSqlParameterSource("day", key.day()).addValue("metric", key.metric()).addValue("count", count));
            } catch (DataAccessException e) {
                pending.computeIfAbsent(key, k -> new AtomicLong()).addAndGet(count);
                log.warn("Telemetry not saved: {}", e.getMessage());
                return;
            }
        }
    }

    public record DayMetric(LocalDate day, String metric, long count) {
    }

    /** The days since [from], the counts not saved yet included */
    public List<DayMetric> since(LocalDate from) {
        flush();
        return jdbc.query("SELECT day, metric, count FROM public.telemetry_daily WHERE day >= :from ORDER BY day, metric",
            new MapSqlParameterSource("from", from),
            (rs, row) -> new DayMetric(rs.getObject(1, LocalDate.class), rs.getString(2), rs.getLong(3)));
    }

    /** The errors of [day] ({@code error:<version>:<type>@<where>}) and their counts, the counts not saved yet included */
    public Map<String, Long> errorsOn(LocalDate day) {
        flush();
        Map<String, Long> errors = new java.util.LinkedHashMap<>();
        jdbc.query("SELECT metric, count FROM public.telemetry_daily WHERE day = :day AND metric LIKE 'error:%'",
            new MapSqlParameterSource("day", day), rs -> {
                errors.put(rs.getString(1), rs.getLong(2));
            });
        return errors;
    }

    /**
     * The errors seen in the [days] days before [day], as {@code <type>@<where>} whatever the version; null when nothing at all
     * was sent then (the apps' first days: every error would look new)
     */
    public java.util.Set<String> errorsBefore(LocalDate day, int days) {
        MapSqlParameterSource range = new MapSqlParameterSource("from", day.minusDays(days)).addValue("day", day);
        Boolean any = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM public.telemetry_daily WHERE day >= :from AND day < :day)", range,
            Boolean.class);
        if (!Boolean.TRUE.equals(any)) {
            return null;
        }
        java.util.Set<String> errors = new java.util.HashSet<>();
        jdbc.query("SELECT DISTINCT metric FROM public.telemetry_daily WHERE day >= :from AND day < :day AND metric LIKE 'error:%'", range,
            rs -> {
                errors.add(errorKey(rs.getString(1)));
            });
        return errors;
    }

    /** {@code <type>@<where>} of {@code error:<version>:<type>@<where>} (a version has no colon) */
    public static String errorKey(String metric) {
        int version = metric.indexOf(':', "error:".length());
        return version < 0 ? metric : metric.substring(version + 1);
    }

    /** The version of {@code error:<version>:<type>@<where>} */
    public static String errorVersion(String metric) {
        int version = metric.indexOf(':', "error:".length());
        return version < 0 ? "unknown" : metric.substring("error:".length(), version);
    }
}
