package com.gdamiens.website.client;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.lang3.StringUtils;

/**
 * Values of the PRIM real-time feeds (SIRI Lite) as the API gives them to the apps, whatever their spelling: the
 * same status comes as {@code onTime} from stop-monitoring and {@code ON_TIME} from estimated-timetable, and an empty
 * text often stands for nothing.
 */
public final class SiriValues {

    /** A stop that will not be served: cancelled, or passed without stopping */
    public static final String CANCELLED = "cancelled";

    public static final String MISSED = "missed";

    public static final String ARRIVED = "arrived";

    public static final String DEPARTED = "departed";

    /** Statuses as sent to the apps, by their spelling without case nor underscore */
    private static final Map<String, String> STATUSES = Stream.of("onTime", "early", "delayed", CANCELLED, MISSED, ARRIVED, DEPARTED,
            "notExpected")
        .collect(Collectors.toMap(status -> status.toLowerCase(Locale.ROOT), Function.identity()));

    private SiriValues() {
    }

    /**
     * {@code ON_TIME}, {@code onTime} → {@code onTime}; null for nothing, {@code noReport} (no information) or a value
     * the apps wouldn't know
     */
    public static String status(String value) {
        String key = StringUtils.defaultString(value).replace("_", "").trim().toLowerCase(Locale.ROOT);
        return key.equals("canceled") ? CANCELLED : STATUSES.get(key);
    }

    /**
     * Status of a passage as a departure: its departure's, else its arrival's (so a cancelled arrival without a
     * departure status cancels the passage)
     */
    public static String departureStatus(String departureStatus, String arrivalStatus) {
        String departure = status(departureStatus);
        return departure != null ? departure : status(arrivalStatus);
    }

    /** The stop won't be (or wasn't) served: {@code cancelled} or {@code missed} */
    public static boolean gone(String status) {
        return CANCELLED.equals(status) || MISSED.equals(status);
    }

    /** First platform given, "unknown" (sometimes sent for none) and blanks left out; null without any */
    public static String platform(String... values) {
        return Stream.of(values).map(StringUtils::trimToNull).filter(Objects::nonNull)
            .filter(value -> !value.equalsIgnoreCase("unknown"))
            .findFirst().orElse(null);
    }

    /** {@code short} or {@code long} from {@code VehicleFeatureRef} ({@code shortTrain}, {@code longTrain}); null otherwise */
    public static String trainLength(List<String> features) {
        if (features == null) {
            return null;
        }
        for (String feature : features) {
            String value = StringUtils.defaultString(feature).trim();
            if (value.equalsIgnoreCase("shortTrain")) {
                return "short";
            }
            if (value.equalsIgnoreCase("longTrain")) {
                return "long";
            }
        }
        return null;
    }

    /** {@code STIF:StopPoint:Q:12274:} → {@code IDFM:12274}, null for anything else (a stop area, an empty ref) */
    public static String quayId(String ref) {
        String[] parts = StringUtils.defaultString(ref).split(":");
        return parts.length > 3 && parts[1].equals("StopPoint") && parts[2].equals("Q") && StringUtils.isNotBlank(parts[3])
            ? "IDFM:" + parts[3] : null;
    }
}
