package com.gdamiens.website.client;

import com.gdamiens.website.client.siri.ArrivalPlatformName;
import com.gdamiens.website.client.siri.ArrivalStopAssignment;
import com.gdamiens.website.client.siri.CallNote;
import com.gdamiens.website.client.siri.DeparturePlatformName;
import com.gdamiens.website.client.siri.DepartureStopAssignment;
import com.gdamiens.website.client.siri.DestinationDisplay;
import com.gdamiens.website.client.siri.DestinationName;
import com.gdamiens.website.client.siri.DirectionName;
import com.gdamiens.website.client.siri.ExpectedQuayRef;
import com.gdamiens.website.client.siri.JourneyNote;
import com.gdamiens.website.client.siri.JourneyPatternName;
import com.gdamiens.website.client.siri.LineRef;
import com.gdamiens.website.client.siri.MonitoredCall;
import com.gdamiens.website.client.siri.MonitoredStopVisit;
import com.gdamiens.website.client.siri.MonitoredVehicleJourney;
import com.gdamiens.website.client.siri.MonitoringRef;
import com.gdamiens.website.client.siri.StopPointName;
import com.gdamiens.website.client.siri.VehicleJourneyName;
import org.apache.commons.lang3.StringUtils;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A vehicle expected at a stop area, from a PRIM stop-monitoring visit (SIRI Lite {@code MonitoredStopVisit})
 *
 * @param lineId             IDFM line id ({@code C01371}), from {@code STIF:Line::C01371:}
 * @param destination        destination name, else its display, else the direction
 * @param departureStatus    normalized ({@link SiriValues#status}), the arrival's when it says nothing (see
 *                           {@link SiriValues#departureStatus})
 * @param arrivalStatus      normalized
 * @param platform           departure platform, else arrival platform; null when unknown
 * @param vehicleJourneyName SNCF train number or mission code
 * @param journeyNote        SNCF mission code on some lines: {@code JourneyNote}, else {@code JourneyPatternName}, which
 *                           replaces it on IDFM's new real-time platform
 * @param quayId             GTFS quay of the visit ({@code IDFM:12274} from {@code STIF:StopPoint:Q:12274:}): its
 *                           departure's {@code ExpectedQuayRef}, else its arrival's, else its {@code MonitoringRef} (a quay
 *                           on IDFM's former platform, the stop area asked for on the new one); null when none is a quay
 * @param boarding           false when no one may board ({@code DepartureBoardingActivity} {@code noBoarding}: a train
 *                           ending its trip here), true when they may, null when not said
 * @param trainLength        {@code short} or {@code long} train ({@code VehicleFeatureRef}), null when not said
 * @param note               note about this stop ({@code CallNote}), null without
 * @param arrivalPlatform    arrival platform, else departure platform; null when unknown
 * @param alighting          false when no one may get off ({@code ArrivalBoardingActivity} {@code noAlighting}: the
 *                           vehicle's first stop, a stop for boarding only), true when they may, null when not said
 */
public record StopCall(String lineId, String destination, Instant aimedDeparture, Instant expectedDeparture,
                       Instant aimedArrival, Instant expectedArrival, String departureStatus, String arrivalStatus,
                       String platform, Boolean vehicleAtStop, String vehicleJourneyName, String journeyNote, String stopName,
                       String quayId, Boolean boarding, String trainLength, String note, String arrivalPlatform,
                       Boolean alighting) {

    /** Expected departure, else arrival, else the aimed ones; null without any time */
    public Instant departureTime() {
        return firstNonNull(expectedDeparture, expectedArrival, aimedDeparture, aimedArrival);
    }

    /** Expected arrival, else departure, else the aimed ones; null without any time */
    public Instant arrivalTime() {
        return firstNonNull(expectedArrival, expectedDeparture, aimedArrival, aimedDeparture);
    }

    /** Aimed departure, else arrival */
    public Instant aimedTime() {
        return firstNonNull(aimedDeparture, aimedArrival);
    }

    /** The same passage, without what was said of the vehicle being at the stop */
    public StopCall withoutPresence() {
        return new StopCall(lineId, destination, aimedDeparture, expectedDeparture, aimedArrival, expectedArrival,
            SiriValues.ARRIVED.equals(departureStatus) ? null : departureStatus, arrivalStatus, platform, null, vehicleJourneyName,
            journeyNote, stopName, quayId, boarding, trainLength, note, arrivalPlatform, alighting);
    }

    /** @return null for a visit without line */
    public static StopCall from(MonitoredStopVisit visit) {
        MonitoredVehicleJourney journey = visit == null ? null : visit.getMonitoredVehicleJourney();
        String lineId = Optional.ofNullable(journey).map(MonitoredVehicleJourney::getLineRef).map(LineRef::getValue)
            .map(StopCall::lineId).orElse(null);
        if (lineId == null) {
            return null;
        }
        MonitoredCall call = journey.getMonitoredCall();
        Optional<MonitoredCall> monitoredCall = Optional.ofNullable(call);

        String destinationDisplay = monitoredCall.map(MonitoredCall::getDestinationDisplay).orElse(List.of()).stream()
            .map(DestinationDisplay::getValue)
            .filter(Objects::nonNull)
            .collect(Collectors.joining(", "));
        String destination = firstNonBlank(first(journey.getDestinationName(), DestinationName::getValue), destinationDisplay,
            first(journey.getDirectionName(), DirectionName::getValue));

        return new StopCall(lineId, destination,
            monitoredCall.map(MonitoredCall::getAimedDepartureTime).map(StopCall::parse).orElse(null),
            monitoredCall.map(MonitoredCall::getExpectedDepartureTime).map(StopCall::parse).orElse(null),
            monitoredCall.map(MonitoredCall::getAimedArrivalTime).map(StopCall::parse).orElse(null),
            monitoredCall.map(MonitoredCall::getExpectedArrivalTime).map(StopCall::parse).orElse(null),
            SiriValues.departureStatus(monitoredCall.map(MonitoredCall::getDepartureStatus).orElse(null),
                monitoredCall.map(MonitoredCall::getArrivalStatus).orElse(null)),
            SiriValues.status(monitoredCall.map(MonitoredCall::getArrivalStatus).orElse(null)),
            SiriValues.platform(
                monitoredCall.map(MonitoredCall::getDeparturePlatformName).map(DeparturePlatformName::getValue).orElse(null),
                monitoredCall.map(MonitoredCall::getArrivalPlatformName).map(ArrivalPlatformName::getValue).orElse(null)),
            monitoredCall.map(MonitoredCall::getVehicleAtStop).orElse(null),
            first(journey.getVehicleJourneyName(), VehicleJourneyName::getValue),
            firstNonBlank(first(journey.getJourneyNote(), JourneyNote::getValue),
                first(journey.getJourneyPatternName(), JourneyPatternName::getValue)),
            StringUtils.trimToNull(first(monitoredCall.map(MonitoredCall::getStopPointName).orElse(null), StopPointName::getValue)),
            quayId(call, visit),
            boarding(monitoredCall.map(MonitoredCall::getDepartureBoardingActivity).orElse(null)),
            SiriValues.trainLength(journey.getVehicleFeatureRef()),
            note(monitoredCall.map(MonitoredCall::getCallNote).orElse(null)),
            SiriValues.platform(
                monitoredCall.map(MonitoredCall::getArrivalPlatformName).map(ArrivalPlatformName::getValue).orElse(null),
                monitoredCall.map(MonitoredCall::getDeparturePlatformName).map(DeparturePlatformName::getValue).orElse(null)),
            alighting(monitoredCall.map(MonitoredCall::getArrivalBoardingActivity).orElse(null)));
    }

    /** {@code noAlighting} → false, {@code alighting} → true, else null */
    static Boolean alighting(String activity) {
        String value = StringUtils.trimToEmpty(activity);
        if (value.equalsIgnoreCase("noAlighting")) {
            return false;
        }
        return value.equalsIgnoreCase("alighting") ? true : null;
    }

    /** The quay the vehicle leaves from, else arrives at, else the one monitored */
    private static String quayId(MonitoredCall call, MonitoredStopVisit visit) {
        Optional<MonitoredCall> monitoredCall = Optional.ofNullable(call);
        return Stream.of(
                monitoredCall.map(MonitoredCall::getDepartureStopAssignment).map(DepartureStopAssignment::getExpectedQuayRef)
                    .map(ExpectedQuayRef::getValue).orElse(null),
                monitoredCall.map(MonitoredCall::getArrivalStopAssignment).map(ArrivalStopAssignment::getExpectedQuayRef)
                    .map(ExpectedQuayRef::getValue).orElse(null),
                Optional.ofNullable(visit.getMonitoringRef()).map(MonitoringRef::getValue).orElse(null))
            .map(SiriValues::quayId)
            .filter(Objects::nonNull)
            .findFirst().orElse(null);
    }

    /** {@code noBoarding} → false, {@code boarding} → true, else null */
    static Boolean boarding(String activity) {
        String value = StringUtils.trimToEmpty(activity);
        if (value.equalsIgnoreCase("noBoarding")) {
            return false;
        }
        return value.equalsIgnoreCase("boarding") ? true : null;
    }

    /**
     * The notes, but the operator's sign fragments made to come before a time ("BUS ESTIME DANS", "PROCHAIN PASSAGE
     * DANS"): shown alone they say nothing ("167 · BUS ESTIME DANS · 37 min"). Whole messages ("DERNIER PASSAGE",
     * "ARRET NON DESSERVI") are kept.
     */
    static String note(List<CallNote> notes) {
        if (notes == null) {
            return null;
        }
        return StringUtils.trimToNull(notes.stream().map(CallNote::getValue).map(StringUtils::trimToNull).filter(Objects::nonNull)
            .filter(note -> !isTimeFragment(note))
            .distinct().collect(Collectors.joining(" · ")));
    }

    /** A sign's text ending where its time comes: "… DANS", "… ESTIME" */
    static boolean isTimeFragment(String note) {
        return SIGN_FRAGMENT.matcher(StringUtils.stripAccents(note)).find();
    }

    private static final java.util.regex.Pattern SIGN_FRAGMENT =
        java.util.regex.Pattern.compile("(?i)(\\bdans|\\bestimee?s?)\\s*[:.…-]*\\s*$");


    /** {@code STIF:Line::C01371:} → {@code C01371} */
    static String lineId(String siriLineRef) {
        return Stream.of(siriLineRef.split(":")).filter(StringUtils::isNotBlank).reduce((first, second) -> second).orElse(null);
    }

    private static <T> String first(List<T> values, Function<T, String> value) {
        return values == null || values.isEmpty() ? null : value.apply(values.getFirst());
    }

    private static String firstNonBlank(String... values) {
        return Stream.of(values).filter(StringUtils::isNotBlank).findFirst().orElse(null);
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        return Stream.of(values).filter(Objects::nonNull).findFirst().orElse(null);
    }

    private static Instant parse(String value) {
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
