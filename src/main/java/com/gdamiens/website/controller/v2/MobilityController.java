package com.gdamiens.website.controller.v2;

import com.gdamiens.website.utils.ParisTime;
import com.gdamiens.website.controller.object.v2.DepartedRide;
import com.gdamiens.website.controller.object.v2.BikeStation;
import com.gdamiens.website.controller.object.v2.Disruption;
import com.gdamiens.website.controller.object.v2.JourneyOption;
import com.gdamiens.website.controller.object.v2.JourneyPlan;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.LinePaths;
import com.gdamiens.website.controller.object.v2.LineServiceHours;
import com.gdamiens.website.controller.object.v2.MapVehicles;
import com.gdamiens.website.controller.object.v2.LineTraffic;
import com.gdamiens.website.controller.object.v2.Ride;
import com.gdamiens.website.controller.object.v2.RideSpan;
import com.gdamiens.website.controller.object.v2.SearchResult;
import com.gdamiens.website.controller.object.v2.PlaceResult;
import com.gdamiens.website.controller.object.v2.StopAreaDetail;
import com.gdamiens.website.controller.object.v2.StopAreaSummary;
import com.gdamiens.website.controller.object.v2.StopDepartures;
import com.gdamiens.website.controller.object.v2.StopServiceHours;
import com.gdamiens.website.controller.object.v2.Timetable;
import com.gdamiens.website.controller.object.v2.Vehicle;
import com.gdamiens.website.controller.object.v2.VehicleRun;
import com.gdamiens.website.exceptions.CustomException;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.security.ClientAddress;
import com.gdamiens.website.security.UsageBudgets;
import com.gdamiens.website.service.BikeService;
import com.gdamiens.website.service.DepartureService;
import com.gdamiens.website.service.JourneyService;
import com.gdamiens.website.service.MapVehicleService;
import com.gdamiens.website.service.JourneyService.JourneyQuery;
import com.gdamiens.website.service.JourneyService.WalkingSpeed;
import com.gdamiens.website.service.NetworkService;
import com.gdamiens.website.service.RideService;
import com.gdamiens.website.service.SearchService;
import com.gdamiens.website.service.ServiceHoursService;
import com.gdamiens.website.service.TimetableService;
import com.gdamiens.website.service.TrafficService;
import com.gdamiens.website.service.VehicleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Mobility endpoints for the apps: compact DTOs, stop areas ({@code IDFM:71264}) and IDFM line ids ({@code C01371})
 * everywhere.
 */
@RestController
@RequestMapping("/api/v2")
public class MobilityController {

    private static final int MAX_RADIUS = 2000;
    /** Stop areas a nearby search gives at most */
    private static final int MAX_NEARBY = 200;
    /**
     * Stop areas a box gives at most: the apps' map shows every stop of the part of the town on the screen as a dot,
     * about 950 in the middle of Paris on a 1920 px wide window (10 × 6.5 km), 1650 on a 2560 px one
     */
    private static final int MAX_IN_BOX = 1500;
    /** The widest box asked for, in degrees (about 35 km across in Paris): the map shows stops only from a part of the town */
    private static final double MAX_BOX_DEGREES = 0.5;
    /** The widest box of bus paths, in degrees (about 7 km across in Paris): the map draws them close up only */
    private static final double MAX_BUS_BOX_DEGREES = 0.1;

    /** The widest box of the buses' vehicles, in degrees (a large screen showing a neighbourhood): hundreds of lines further */
    private static final double MAX_BUS_VEHICLES_DEGREES = 0.2;

    /** The widest box of the other vehicles, in degrees: the whole region */
    private static final double MAX_VEHICLES_DEGREES = 5;

    private final NetworkService networkService;

    private final DepartureService departureService;

    private final SearchService searchService;

    private final JourneyService journeyService;

    private final TrafficService trafficService;

    private final VehicleService vehicleService;

    private final MapVehicleService mapVehicleService;

    private final RideService rideService;

    private final TimetableService timetableService;

    private final ServiceHoursService serviceHoursService;

    private final BikeService bikeService;

    private final UsageBudgets usageBudgets;

    public MobilityController(NetworkService networkService, DepartureService departureService, SearchService searchService,
                              JourneyService journeyService, TrafficService trafficService, VehicleService vehicleService,
                              MapVehicleService mapVehicleService,
                              RideService rideService, TimetableService timetableService, ServiceHoursService serviceHoursService,
                              BikeService bikeService, UsageBudgets usageBudgets) {
        this.networkService = networkService;
        this.departureService = departureService;
        this.searchService = searchService;
        this.journeyService = journeyService;
        this.trafficService = trafficService;
        this.vehicleService = vehicleService;
        this.mapVehicleService = mapVehicleService;
        this.rideService = rideService;
        this.timetableService = timetableService;
        this.serviceHoursService = serviceHoursService;
        this.bikeService = bikeService;
        this.usageBudgets = usageBudgets;
    }

    @GetMapping("/journeys")
    @Operation(summary = "Journey options between two places, real time when available (counted in the caller's daily journey searches: 429 journey_limit or guest_journey_limit beyond)",
        security = @SecurityRequirement(name = "Auth. Token"))
    public JourneyPlan getJourneys(
        @Parameter(hidden = true) Authentication authentication,
        @Parameter(hidden = true) HttpServletRequest request,
        @Parameter(description = "lat,lon or stop area id", example = "48.8443,2.3730") @RequestParam String from,
        @Parameter(description = "lat,lon or stop area id", example = "IDFM:71264") @RequestParam String to,
        @Parameter(description = "ISO-8601 instant (e.g. 2026-10-03T08:30:00Z), now when absent") @RequestParam(required = false) Instant datetime,
        @Parameter(description = "datetime is the arrival time") @RequestParam(defaultValue = "false") boolean arriveBy,
        @Parameter(description = "Allowed public transport modes, all when absent") @RequestParam(required = false) List<TransportMode> modes,
        @Parameter(description = "Step-free journeys only") @RequestParam(defaultValue = "false") boolean wheelchair,
        @RequestParam(defaultValue = "NORMAL") WalkingSpeed walkingSpeed,
        @Parameter(description = "At most this many transfers") @RequestParam(required = false) Integer maxTransfers,
        @Parameter(description = "Vélib allowed before and after public transport") @RequestParam(defaultValue = "false") boolean bikeShare) {
        return counted(authentication, request,
            () -> journeyService.plan(new JourneyQuery(from, to, datetime, arriveBy, modes, wheelchair, walkingSpeed, maxTransfers, bikeShare)));
    }

    @GetMapping("/journeys/walk")
    @Operation(summary = "The walking path between two places, leaving now: GO's walk again for a traveller off it, as a journey of one "
        + "walking section (counted in the caller's daily journey searches); 404 when there is none",
        security = @SecurityRequirement(name = "Auth. Token"))
    public JourneyOption getWalk(
        @Parameter(hidden = true) Authentication authentication,
        @Parameter(hidden = true) HttpServletRequest request,
        @Parameter(description = "lat,lon or stop area id", example = "48.8443,2.3730") @RequestParam String from,
        @Parameter(description = "lat,lon or stop area id", example = "IDFM:71264") @RequestParam String to,
        @RequestParam(defaultValue = "NORMAL") WalkingSpeed walkingSpeed) {
        return counted(authentication, request, () -> journeyService.walk(from, to, walkingSpeed)
            .orElseThrow(() -> new CustomException("No walking path between these places", HttpStatus.NOT_FOUND)));
    }

    /** A journey search counted in the caller's budgets, unless it fails on our side or PRIM's: not when it is refused or finds nothing */
    private <T> T counted(Authentication authentication, HttpServletRequest request, Supplier<T> search) {
        UsageBudgets.CountedJourney journey = usageBudgets.consumeJourney(authentication, ClientAddress.of(request));
        try {
            return search.get();
        } catch (RuntimeException e) {
            if (!(e instanceof CustomException answer) || answer.getHttpStatus().is5xxServerError()) {
                journey.giveBack();
            }
            throw e;
        }
    }

    @GetMapping("/search")
    @Operation(summary = "Search lines, stop areas (GTFS), addresses (IGN Géoplateforme) and places (OpenStreetMap through Photon); "
        + "a kind of place near the caller (\"pharmacie\") gives the closest ones",
        security = @SecurityRequirement(name = "Auth. Token"))
    public SearchResult search(@Parameter(example = "chatelet") @RequestParam String q,
                               @Parameter(description = "Places, at most 20") @RequestParam(defaultValue = "10") int limit,
                               @Parameter(description = "The caller's position: what is close comes first") @RequestParam(required = false) Double lat,
                               @RequestParam(required = false) Double lon) {
        return searchService.search(q, Math.clamp(limit, 1, 20), lat == null || lon == null ? null : lat, lat == null || lon == null ? null : lon);
    }

    @GetMapping("/places/reverse")
    @Operation(summary = "The position named after its closest address (within 250 m), 404 when there is none",
        security = @SecurityRequirement(name = "Auth. Token"))
    public ResponseEntity<PlaceResult> reverse(@RequestParam double lat, @RequestParam double lon) {
        checkPosition(lat, lon);
        return ResponseEntity.of(searchService.reverse(lat, lon));
    }

    @GetMapping("/nearby")
    @Operation(summary = "Stop areas around a position with their lines, closest first", security = @SecurityRequirement(name = "Auth. Token"))
    public List<StopAreaSummary> getNearby(@Parameter(hidden = true) HttpServletResponse response,
                                           @RequestParam double lat, @RequestParam double lon,
                                           @Parameter(description = "Meters, at most 2000") @RequestParam(defaultValue = "500") int radius,
                                           @Parameter(description = "At most 200") @RequestParam(defaultValue = "20") int limit) {
        checkPosition(lat, lon);
        List<StopAreaSummary> stops = networkService.getNearbyStopAreas(lat, lon, Math.clamp(radius, 1, MAX_RADIUS), Math.clamp(limit, 1, MAX_NEARBY));
        Freshness.say(response, Freshness.NETWORK);
        return stops;
    }

    @GetMapping("/stops")
    @Operation(summary = "Stop areas inside a box with their lines, the closest to its center when there are more than the limit",
        security = @SecurityRequirement(name = "Auth. Token"))
    public List<StopAreaSummary> getStopAreasInBox(@Parameter(hidden = true) HttpServletResponse response,
                                                   @RequestParam double minLat, @RequestParam double minLon,
                                                   @RequestParam double maxLat, @RequestParam double maxLon,
                                                   @Parameter(description = "At most 1500") @RequestParam(defaultValue = "500") int limit) {
        checkPosition(minLat, minLon);
        checkPosition(maxLat, maxLon);
        if (!(minLat <= maxLat && minLon <= maxLon && maxLat - minLat <= MAX_BOX_DEGREES && maxLon - minLon <= MAX_BOX_DEGREES)) {
            throw new CustomException("Invalid box", HttpStatus.BAD_REQUEST);
        }
        List<StopAreaSummary> stops = networkService.getStopAreasInBox(minLat, minLon, maxLat, maxLon, Math.clamp(limit, 1, MAX_IN_BOX));
        Freshness.say(response, Freshness.NETWORK);
        return stops;
    }

    @GetMapping("/stations")
    @Operation(summary = "Every station of the metro, RER, train, tram and cable car lines, with those lines, for a map of the whole network",
        security = @SecurityRequirement(name = "Auth. Token"))
    public List<StopAreaSummary> getStations(@Parameter(hidden = true) HttpServletResponse response) {
        List<StopAreaSummary> stations = networkService.getStations();
        Freshness.say(response, Freshness.NETWORK);
        return stations;
    }

    @GetMapping("/line-paths")
    @Operation(summary = "Paths of every metro, RER, train, tram and cable car line, for a map of the whole network",
        security = @SecurityRequirement(name = "Auth. Token"))
    public List<LinePaths> getGuidedLinePaths(@Parameter(hidden = true) HttpServletResponse response) {
        List<LinePaths> paths = networkService.getGuidedLinePaths();
        Freshness.say(response, Freshness.NETWORK);
        return paths;
    }

    @GetMapping("/line-paths/bus")
    @Operation(summary = "Paths of the bus lines crossing a box, cut to it", security = @SecurityRequirement(name = "Auth. Token"))
    public List<LinePaths> getBusPathsInBox(@Parameter(hidden = true) HttpServletResponse response,
                                            @RequestParam double minLat, @RequestParam double minLon,
                                            @RequestParam double maxLat, @RequestParam double maxLon) {
        checkPosition(minLat, minLon);
        checkPosition(maxLat, maxLon);
        if (!(minLat <= maxLat && minLon <= maxLon && maxLat - minLat <= MAX_BUS_BOX_DEGREES && maxLon - minLon <= MAX_BUS_BOX_DEGREES)) {
            throw new CustomException("Invalid box", HttpStatus.BAD_REQUEST);
        }
        List<LinePaths> paths = networkService.getBusPathsInBox(minLat, minLon, maxLat, maxLon);
        Freshness.say(response, Freshness.NETWORK);
        return paths;
    }

    @GetMapping("/nearby/departures")
    @Operation(summary = "Next departures of the stop areas around a position, closest first", security = @SecurityRequirement(name = "Auth. Token"))
    public List<StopDepartures> getNearbyDepartures(@Parameter(hidden = true) HttpServletResponse response,
                                                    @RequestParam double lat, @RequestParam double lon,
                                                    @Parameter(description = "Meters, at most 2000") @RequestParam(defaultValue = "500") int radius,
                                                    @Parameter(description = "Stop areas, at most 10") @RequestParam(defaultValue = "5") int maxStops,
                                                    @Parameter(description = "Departures per line and destination, at most 5") @RequestParam(defaultValue = "3") int limit) {
        checkPosition(lat, lon);
        List<StopDepartures> departures = departureService.getNearbyDepartures(lat, lon, Math.clamp(radius, 1, MAX_RADIUS), Math.clamp(maxStops, 1, 10), limit);
        Freshness.say(response, departureService.freshFor(departures));
        return departures;
    }

    @GetMapping("/stops/{stopAreaId}")
    @Operation(summary = "Stop area with its lines, quays and walking connections", security = @SecurityRequirement(name = "Auth. Token"))
    public StopAreaDetail getStopArea(@Parameter(hidden = true) HttpServletResponse response,
                                      @Parameter(example = "IDFM:71264") @PathVariable String stopAreaId) {
        StopAreaDetail stopArea = networkService.getStopArea(stopAreaId).orElseThrow(() -> notFound("Stop area " + stopAreaId));
        Freshness.say(response, Freshness.NETWORK);
        return stopArea;
    }

    @GetMapping("/stops/{stopAreaId}/departures")
    @Operation(summary = "Next departures of a stop area, real time when available, scheduled otherwise", security = @SecurityRequirement(name = "Auth. Token"))
    public StopDepartures getStopDepartures(@Parameter(hidden = true) HttpServletResponse response,
                                            @Parameter(example = "IDFM:71264") @PathVariable String stopAreaId,
                                            @Parameter(description = "Only this line", example = "C01371") @RequestParam(required = false) String lineId,
                                            @Parameter(description = "Departures per line and destination, at most 5") @RequestParam(defaultValue = "3") int limit) {
        StopDepartures departures = departureService.getDepartures(stopAreaId, lineId, limit).orElseThrow(() -> notFound("Stop area " + stopAreaId));
        Freshness.say(response, departureService.freshFor(stopAreaId));
        return departures;
    }

    @GetMapping("/stops/{stopAreaId}/timetable")
    @Operation(summary = "Scheduled departures of a line from a stop area over a day, per direction", security = @SecurityRequirement(name = "Auth. Token"))
    public Timetable getTimetable(@Parameter(hidden = true) HttpServletResponse response,
                                  @Parameter(example = "IDFM:71264") @PathVariable String stopAreaId,
                                  @Parameter(example = "C01742") @RequestParam String lineId,
                                  @Parameter(description = "Day, today by default; with serviceDay, the service day running now by default (until 3:00, the day before)")
                                  @RequestParam(required = false) LocalDate date,
                                  @Parameter(description = "Whole service day, as the service hours: up to the last departure of the night, whichever calendar it is on, "
                                      + "and without the night before's. By default the GTFS day alone, from midnight, with its departures after 24:00")
                                  @RequestParam(defaultValue = "false") boolean serviceDay) {
        LocalDate day = serviceDay ? serviceDay(date) : date == null ? LocalDate.now(ParisTime.ZONE) : date;
        Timetable timetable = (serviceDay ? timetableService.getServiceDayTimetable(stopAreaId, lineId, day)
            : timetableService.getTimetable(stopAreaId, lineId, day))
            .orElseThrow(() -> notFound("Stop area " + stopAreaId + " or line " + lineId));
        Freshness.say(response, Freshness.NETWORK);
        return timetable;
    }

    @GetMapping("/stops/{stopAreaId}/service-hours")
    @Operation(summary = "First and last scheduled departures of each line leaving a stop area over a day, and their frequency per period of the day",
        security = @SecurityRequirement(name = "Auth. Token"))
    public StopServiceHours getStopServiceHours(@Parameter(hidden = true) HttpServletResponse response,
                                                @Parameter(example = "IDFM:71264") @PathVariable String stopAreaId,
                                                @Parameter(description = "Service day, the one running now by default (until 3:00, the day before: departures after midnight belong to it)")
                                                @RequestParam(required = false) LocalDate date) {
        StopServiceHours hours = serviceHoursService.getStopServiceHours(stopAreaId, serviceDay(date)).orElseThrow(() -> notFound("Stop area " + stopAreaId));
        Freshness.say(response, Freshness.NETWORK);
        return hours;
    }

    @GetMapping("/bikes/stations")
    @Operation(summary = "Vélib stations inside a box with their available bikes and docks (at most 300)", security = @SecurityRequirement(name = "Auth. Token"))
    public List<BikeStation> getBikeStations(@Parameter(hidden = true) HttpServletResponse response,
                                             @RequestParam double minLat, @RequestParam double minLon,
                                             @RequestParam double maxLat, @RequestParam double maxLon) {
        checkPosition(minLat, minLon);
        checkPosition(maxLat, maxLon);
        List<BikeStation> stations = bikeService.getStations(minLat, minLon, maxLat, maxLon);
        Freshness.say(response, bikeService.freshFor());
        return stations;
    }

    @GetMapping("/bikes/nearby")
    @Operation(summary = "Vélib stations around a position, closest first", security = @SecurityRequirement(name = "Auth. Token"))
    public List<BikeStation> getNearbyBikeStations(@Parameter(hidden = true) HttpServletResponse response,
                                                   @RequestParam double lat, @RequestParam double lon,
                                                   @Parameter(description = "Meters, at most 2000") @RequestParam(defaultValue = "500") int radius,
                                                   @Parameter(description = "At most 20") @RequestParam(defaultValue = "5") int limit) {
        checkPosition(lat, lon);
        List<BikeStation> stations = bikeService.getNearby(lat, lon, Math.clamp(radius, 1, MAX_RADIUS), Math.clamp(limit, 1, 20));
        Freshness.say(response, bikeService.freshFor());
        return stations;
    }

    @GetMapping("/lines/{lineId}")
    @Operation(summary = "Line with its ordered stops and drawn path, per direction and branch", security = @SecurityRequirement(name = "Auth. Token"))
    public LineDetail getLine(@Parameter(hidden = true) HttpServletResponse response,
                              @Parameter(example = "C01371") @PathVariable String lineId) {
        LineDetail line = networkService.getLineDetail(lineId).orElseThrow(() -> notFound("Line " + lineId));
        Freshness.say(response, Freshness.NETWORK);
        return line;
    }

    @GetMapping("/lines/{lineId}/service-hours")
    @Operation(summary = "First and last scheduled departures of each direction of a line over a day (at its busiest stop), and its frequency per period of the day",
        security = @SecurityRequirement(name = "Auth. Token"))
    public LineServiceHours getLineServiceHours(@Parameter(hidden = true) HttpServletResponse response,
                                                @Parameter(example = "C01371") @PathVariable String lineId,
                                                @Parameter(description = "Service day, the one running now by default (until 3:00, the day before: departures after midnight belong to it)")
                                                @RequestParam(required = false) LocalDate date) {
        LineServiceHours hours = serviceHoursService.getLineServiceHours(lineId, serviceDay(date)).orElseThrow(() -> notFound("Line " + lineId));
        Freshness.say(response, Freshness.NETWORK);
        return hours;
    }

    @GetMapping("/vehicles")
    @Operation(summary = "Vehicles of every line in a box, each with its way of the next minutes, for a map (real time of the whole network: no request per line). "
        + "Buses in a box of 0.2 degree at most", security = @SecurityRequirement(name = "Auth. Token"))
    public MapVehicles getMapVehicles(@Parameter(hidden = true) HttpServletResponse response,
                                      @RequestParam double minLat, @RequestParam double minLon,
                                      @RequestParam double maxLat, @RequestParam double maxLon,
                                      @Parameter(description = "Modes to give, all of them by default") @RequestParam(required = false) Set<TransportMode> modes) {
        checkPosition(minLat, minLon);
        checkPosition(maxLat, maxLon);
        Set<TransportMode> asked = modes == null || modes.isEmpty() ? EnumSet.allOf(TransportMode.class) : modes;
        double widest = asked.contains(TransportMode.BUS) || asked.contains(TransportMode.NOCTILIEN) ? MAX_BUS_VEHICLES_DEGREES : MAX_VEHICLES_DEGREES;
        // A hair wider: the sides come rounded
        if (!(minLat <= maxLat && minLon <= maxLon && maxLat - minLat <= widest + 1e-6 && maxLon - minLon <= widest + 1e-6)) {
            throw new CustomException("Invalid box", HttpStatus.BAD_REQUEST);
        }
        MapVehicles vehicles = mapVehicleService.getVehicles(new MapVehicleService.Box(minLat, minLon, maxLat, maxLon), asked);
        Freshness.say(response, mapVehicleService.freshFor(vehicles));
        return vehicles;
    }

    @GetMapping("/lines/{lineId}/vehicles")
    @Operation(summary = "Vehicles of a line between two stops of its branches (directions/branches of GET /lines/{id}), from real time", security = @SecurityRequirement(name = "Auth. Token"))
    public List<Vehicle> getLineVehicles(@Parameter(hidden = true) HttpServletResponse response,
                                         @Parameter(example = "C01371") @PathVariable String lineId) {
        networkService.getLine(lineId).orElseThrow(() -> notFound("Line " + lineId));
        List<Vehicle> vehicles = vehicleService.getVehiclesWithStops(lineId);
        Freshness.say(response, vehicleService.freshFor(lineId));
        return vehicles;
    }

    @GetMapping("/lines/{lineId}/run")
    @Operation(summary = "A vehicle journey of a line, whole: the stops it already served with their measured times, its next ones, and where it is (real time: "
        + "the line's vehicles' data, never a request of its own). Found by vehicle id, else by train number, else by scheduled time at a stop (a departure of its board)",
        security = @SecurityRequirement(name = "Auth. Token"))
    public VehicleRun getLineRun(@Parameter(hidden = true) HttpServletResponse response,
                                 @Parameter(example = "C01740") @PathVariable String lineId,
                                 @Parameter(description = "Id of a vehicle of GET /lines/{id}/vehicles") @RequestParam(required = false) String vehicle,
                                 @Parameter(description = "Stop area of the departure", example = "IDFM:72124") @RequestParam(required = false) String stop,
                                 @Parameter(description = "Train number of the departure") @RequestParam(required = false) String trainNumber,
                                 @Parameter(description = "Scheduled time of the departure at the stop") @RequestParam(required = false) Instant aimed) {
        networkService.getLine(lineId).orElseThrow(() -> notFound("Line " + lineId));
        if (vehicle == null && trainNumber == null && (stop == null || aimed == null)) {
            throw new CustomException("vehicle, trainNumber, or stop and aimed are needed", HttpStatus.BAD_REQUEST);
        }
        VehicleRun run = vehicleService.getRun(lineId, vehicle, stop, trainNumber, aimed).orElseThrow(() -> notFound("Vehicle journey"));
        Freshness.say(response, vehicleService.freshFor(lineId));
        return run;
    }

    @GetMapping("/lines/{lineId}/departed")
    @Operation(summary = "Vehicles of a line measured leaving a stop area in the last half hour, the last one first (from the real time of its vehicles)",
        security = @SecurityRequirement(name = "Auth. Token"))
    public List<DepartedRide> getLineDeparted(@Parameter(hidden = true) HttpServletResponse response,
                                              @Parameter(example = "C01740") @PathVariable String lineId,
                                              @Parameter(description = "Stop area", example = "IDFM:72124") @RequestParam String from) {
        networkService.getLine(lineId).orElseThrow(() -> notFound("Line " + lineId));
        List<DepartedRide> departed = vehicleService.getDeparted(lineId, from);
        Freshness.say(response, vehicleService.freshFor(lineId));
        return departed;
    }

    @GetMapping("/lines/{lineId}/rides")
    @Operation(summary = "Next departures of a line from a stop area that stop at a further one, with their arrival there", security = @SecurityRequirement(name = "Auth. Token"))
    public List<Ride> getLineRides(@Parameter(hidden = true) HttpServletResponse response,
                                   @Parameter(example = "C01740") @PathVariable String lineId,
                                   @Parameter(description = "Boarding stop area", example = "IDFM:72124") @RequestParam String from,
                                   @Parameter(description = "Alighting stop area", example = "IDFM:71370") @RequestParam String to,
                                   @Parameter(description = "Departures from then on (arrival at a connection), now by default; the 10 minutes before are kept")
                                   @RequestParam(required = false) Instant after,
                                   @Parameter(description = "At most 10") @RequestParam(defaultValue = "6") int limit) {
        networkService.getLine(lineId).orElseThrow(() -> notFound("Line " + lineId));
        if (after != null && after.isAfter(Instant.now().plus(Duration.ofHours(12)))) {
            throw new CustomException("after must be within 12 hours", HttpStatus.BAD_REQUEST);
        }
        List<Ride> rides = rideService.getRides(lineId, from, to, after, limit);
        Freshness.say(response, departureService.freshFor(from));
        return rides;
    }

    @GetMapping("/lines/{lineId}/rides/span")
    @Operation(summary = "First and last scheduled rides of a line from a stop area to a further one over the service day running now, and the first of the next one (last metro of the night)",
        security = @SecurityRequirement(name = "Auth. Token"))
    public RideSpan getLineRideSpan(@Parameter(example = "C01371") @PathVariable String lineId,
                                    @Parameter(description = "Boarding stop area", example = "IDFM:71264") @RequestParam String from,
                                    @Parameter(description = "Alighting stop area", example = "IDFM:71673") @RequestParam String to) {
        networkService.getLine(lineId).orElseThrow(() -> notFound("Line " + lineId));
        return rideService.getSpan(lineId, from, to, Instant.now());
    }

    @GetMapping("/lines/{lineId}/disruptions")
    @Operation(summary = "Active and upcoming (within a week) disruptions of a line", security = @SecurityRequirement(name = "Auth. Token"))
    public List<Disruption> getLineDisruptions(@Parameter(hidden = true) HttpServletResponse response,
                                               @Parameter(example = "C01371") @PathVariable String lineId) {
        networkService.getLine(lineId).orElseThrow(() -> notFound("Line " + lineId));
        List<Disruption> disruptions = trafficService.getLineDisruptions(lineId);
        Freshness.say(response, trafficService.freshFor());
        return disruptions;
    }

    @GetMapping("/lines/{lineId}/closed-stops")
    @Operation(summary = "Stop areas the line doesn't serve now (station closed, stops not served: blocking disruptions)", security = @SecurityRequirement(name = "Auth. Token"))
    public List<String> getLineClosedStops(@Parameter(hidden = true) HttpServletResponse response,
                                           @Parameter(example = "C01371") @PathVariable String lineId) {
        networkService.getLine(lineId).orElseThrow(() -> notFound("Line " + lineId));
        List<String> closed = trafficService.getClosedStops(lineId).stream().sorted().toList();
        Freshness.say(response, trafficService.freshFor());
        return closed;
    }

    @GetMapping("/stops/{stopAreaId}/closed-lines")
    @Operation(summary = "Lines that don't stop at the stop area now (station closed, stops not served: blocking disruptions)", security = @SecurityRequirement(name = "Auth. Token"))
    public List<String> getStopClosedLines(@Parameter(hidden = true) HttpServletResponse response,
                                           @Parameter(example = "IDFM:71264") @PathVariable String stopAreaId) {
        networkService.getStopArea(stopAreaId).orElseThrow(() -> notFound("Stop area " + stopAreaId));
        List<String> closed = trafficService.getClosedLines(stopAreaId).stream().sorted().toList();
        Freshness.say(response, trafficService.freshFor());
        return closed;
    }

    @GetMapping("/stops/{stopAreaId}/disruptions")
    @Operation(summary = "Disruptions of a stop area (elevators, stop not served...) and active disruptions of its lines", security = @SecurityRequirement(name = "Auth. Token"))
    public List<Disruption> getStopDisruptions(@Parameter(hidden = true) HttpServletResponse response,
                                               @Parameter(example = "IDFM:71264") @PathVariable String stopAreaId) {
        List<Disruption> disruptions = trafficService.getStopDisruptions(networkService.getStopArea(stopAreaId).orElseThrow(() -> notFound("Stop area " + stopAreaId)));
        Freshness.say(response, trafficService.freshFor());
        return disruptions;
    }

    @GetMapping("/traffic")
    @Operation(summary = "Traffic state of the metro, RER, Transilien and tram lines, and of every other disrupted line", security = @SecurityRequirement(name = "Auth. Token"))
    public List<LineTraffic> getTraffic(@Parameter(hidden = true) HttpServletResponse response) {
        List<LineTraffic> traffic = trafficService.getTraffic();
        Freshness.say(response, trafficService.freshFor());
        return traffic;
    }

    /** [date], else the service day running now in Paris (the day before until 3:00, its last trips may still run) */
    private static LocalDate serviceDay(LocalDate date) {
        return date == null ? ParisTime.serviceDayAt(Instant.now()) : date;
    }

    private static void checkPosition(double lat, double lon) {
        // Written so that NaN, which "nan" parses to and which is neither above nor below anything, is refused too
        if (!(lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180)) {
            throw new CustomException("Invalid position", HttpStatus.BAD_REQUEST);
        }
    }

    private static CustomException notFound(String what) {
        return new CustomException(what + " not found", HttpStatus.NOT_FOUND);
    }
}
