package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.Connection;
import com.gdamiens.website.controller.object.v2.Entrance;
import com.gdamiens.website.controller.object.v2.LineBranch;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.LineDirection;
import com.gdamiens.website.controller.object.v2.LinePaths;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.Quay;
import com.gdamiens.website.controller.object.v2.StopAreaDetail;
import com.gdamiens.website.controller.object.v2.StopAreaSummary;
import com.gdamiens.website.controller.object.v2.StopRef;
import com.gdamiens.website.model.IDFMRoute;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.repository.NetworkRepository;
import com.gdamiens.website.repository.NetworkRepository.ConnectionRow;
import com.gdamiens.website.repository.NetworkRepository.LinePathRow;
import com.gdamiens.website.repository.NetworkRepository.PatternStop;
import com.gdamiens.website.repository.NetworkRepository.QuayRow;
import com.gdamiens.website.repository.NetworkRepository.RouteRow;
import com.gdamiens.website.repository.NetworkRepository.StopAreaRow;
import com.gdamiens.website.repository.NetworkRepository.TripPatternRow;
import com.gdamiens.website.utils.GeoJson;
import com.gdamiens.website.utils.TtlCache;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Network data (lines, stop areas, line branches) read from the GTFS. Results are cached: the GTFS changes at most
 * twice a day.
 */
@Service
public class NetworkService {

    private static final List<TransportMode> MODE_ORDER = List.of(
        TransportMode.METRO, TransportMode.RER, TransportMode.TRANSILIEN, TransportMode.TER,
        TransportMode.TRAM, TransportMode.BUS, TransportMode.NOCTILIEN);

    private static final Pattern LINE_NAME = Pattern.compile("^(\\D*)(\\d*)(.*)$");

    public static final Comparator<LineSummary> LINE_ORDER = Comparator
        .comparingInt((LineSummary line) -> MODE_ORDER.indexOf(line.mode()))
        .thenComparing(LineSummary::name, NetworkService::compareLineNames);

    private final NetworkRepository networkRepository;

    private final TtlCache<String, Map<String, LineSummary>> linesCache = new TtlCache<>(Duration.ofHours(1), 1);

    private final TtlCache<String, Optional<LineDetail>> lineDetailCache = new TtlCache<>(Duration.ofHours(6), 2000);

    private final TtlCache<String, Optional<StopAreaDetail>> stopAreaCache = new TtlCache<>(Duration.ofHours(1), 5000);

    private final TtlCache<String, List<LinePaths>> guidedPathsCache = new TtlCache<>(Duration.ofHours(6), 1);

    private final TtlCache<String, List<StopAreaSummary>> stationsCache = new TtlCache<>(Duration.ofHours(6), 1);

    /** A new GTFS replaced the previous one: lines, stop areas and branches are read again */
    @EventListener(GtfsImportedEvent.class)
    public void onGtfsImported() {
        linesCache.invalidateAll();
        lineDetailCache.invalidateAll();
        stopAreaCache.invalidateAll();
        guidedPathsCache.invalidateAll();
        stationsCache.invalidateAll();
    }

    /** New rail traces: the metro, RER, train, tram and cable car lines were drawn again */
    @EventListener(GuidedPathsBuiltEvent.class)
    public void onGuidedPathsBuilt() {
        guidedPathsCache.invalidateAll();
    }

    public NetworkService(NetworkRepository networkRepository) {
        this.networkRepository = networkRepository;
    }

    /**
     * @return every line, by IDFM line id ({@code C01371})
     */
    public Map<String, LineSummary> getLines() {
        return linesCache.get("all", k -> toLineSummaries(networkRepository.findAllRoutes()).stream()
            .collect(Collectors.toUnmodifiableMap(LineSummary::id, Function.identity())));
    }

    static List<LineSummary> toLineSummaries(List<RouteRow> routes) {
        Set<String> guided = routes.stream()
            .filter(route -> route.type() != null && route.type() != 3)
            .map(NetworkService::badge)
            .collect(Collectors.toSet());
        return routes.stream().map(route -> toLineSummary(route, isReplacement(route, guided))).toList();
    }

    /**
     * Replacement buses: a bus line named "Remplacement …" by IDFM, or wearing the badge (name and color) of a train,
     * metro or tram line. Never from the operator: it changes when a line is handed to another one (the T4's are
     * STRETTO's, the T13's RATP Cap Arc Sud et Ouest's), and the replacement buses' with it.
     */
    static boolean isReplacement(RouteRow route, Set<String> guidedBadges) {
        return route.type() != null && route.type() == 3
            && (StringUtils.startsWithIgnoreCase(route.longName(), "Remplacement ") || guidedBadges.contains(badge(route)));
    }

    private static String badge(RouteRow route) {
        return StringUtils.trimToEmpty(route.shortName()) + "#" + StringUtils.upperCase(StringUtils.trimToEmpty(route.color()));
    }

    public Optional<LineSummary> getLine(String lineId) {
        return Optional.ofNullable(getLines().get(lineId));
    }

    public List<StopAreaSummary> getNearbyStopAreas(double lat, double lon, int radius, int limit) {
        return withLines(networkRepository.findNearbyStopAreas(lat, lon, radius, limit));
    }

    /**
     * Stop areas inside a box with their lines, at most {@code limit} (the closest to its center): the apps' map
     */
    public List<StopAreaSummary> getStopAreasInBox(double minLat, double minLon, double maxLat, double maxLon, int limit) {
        return withLines(networkRepository.findStopAreasInBox(minLat, minLon, maxLat, maxLon, limit));
    }

    /**
     * The paths of every metro, RER, Transilien, tram and cable car line, the whole network: the apps' map draws them
     * under its stops. Not the TER: some thirty lines all in the same grey, running over the Transilien's tracks and far
     * beyond, that the region's maps leave out
     */
    public List<LinePaths> getGuidedLinePaths() {
        return guidedPathsCache.get("all", k -> toLinePaths(networkRepository.findGuidedLinePaths(), getLines()));
    }

    /**
     * Every station of the network: the stop areas of the metro, RER, train, tram and cable car lines, each with those
     * lines only (not its buses), by id. The apps' map shows them from afar, before the stops of the part it shows
     * ({@link #getStopAreasInBox}); about 1,100 in Île-de-France, read once like the lines' paths.
     */
    public List<StopAreaSummary> getStations() {
        return stationsCache.get("all", k -> networkRepository.findStations().stream()
            .map(row -> new StopAreaSummary(row.id(), row.name(), row.lat(), row.lon(), null, toLineSummaries(row.routeIds())))
            .toList());
    }

    /**
     * The paths of the bus lines crossing a box, cut to it; not the replacement buses (they would draw their train's
     * badge where it doesn't run)
     */
    public List<LinePaths> getBusPathsInBox(double minLat, double minLon, double maxLat, double maxLon) {
        return toLinePaths(networkRepository.findBusPathsInBox(minLat, minLon, maxLat, maxLon), getLines());
    }

    /** The lines running through a box, every mode, in their usual order */
    public List<LineSummary> getLinesInBox(double minLat, double minLon, double maxLat, double maxLon) {
        return toLineSummaries(networkRepository.findRouteIdsInBox(minLat, minLon, maxLat, maxLon));
    }

    /**
     * One entry per line of {@code lines}, its paths together, in the lines' order; lines unknown, replacing another or
     * TER left out
     */
    static List<LinePaths> toLinePaths(List<LinePathRow> rows, Map<String, LineSummary> lines) {
        Map<String, List<List<double[]>>> paths = new LinkedHashMap<>();
        Map<String, List<Double>> offsets = new HashMap<>();
        for (LinePathRow row : rows) {
            LineSummary line = lines.get(IDFMRoute.toLineId(row.routeId()));
            if (line != null && !line.replacement() && line.mode() != TransportMode.TER) {
                for (List<double[]> path : GeoJson.lineStrings(row.geoJson())) {
                    paths.computeIfAbsent(line.id(), id -> new ArrayList<>()).add(path);
                    offsets.computeIfAbsent(line.id(), id -> new ArrayList<>()).add(row.offset());
                }
            }
        }
        return paths.entrySet().stream()
            .map(entry -> new LinePaths(lines.get(entry.getKey()), List.copyOf(entry.getValue()), List.copyOf(offsets.get(entry.getKey()))))
            .sorted(Comparator.comparing(LinePaths::line, LINE_ORDER))
            .toList();
    }

    private List<StopAreaSummary> withLines(List<StopAreaRow> rows) {
        Map<String, List<String>> routeIds = networkRepository.findRouteIdsByStopAreas(rows.stream().map(StopAreaRow::id).toList());

        return rows.stream()
            .map(row -> toSummary(row, routeIds.getOrDefault(row.id(), List.of())))
            .toList();
    }

    public Optional<StopAreaSummary> getStopAreaSummary(String stopAreaId) {
        return getStopArea(stopAreaId)
            .map(detail -> new StopAreaSummary(detail.id(), detail.name(), detail.lat(), detail.lon(), null, detail.lines()));
    }

    public Optional<StopAreaDetail> getStopArea(String stopAreaId) {
        return stopAreaCache.get(stopAreaId, id -> networkRepository.findStopArea(id).map(row -> {
            List<QuayRow> quayRows = networkRepository.findQuays(id);

            List<Quay> quays = quayRows.stream()
                .map(quay -> new Quay(quay.id(), quay.name(), quay.lat(), quay.lon(), quay.platformCode(),
                    quay.wheelchairBoarding(), quay.routeIds().stream().map(IDFMRoute::toLineId).sorted().toList()))
                .toList();

            List<ConnectionRow> connectionRows = networkRepository.findConnections(id);
            Map<String, List<String>> connectionRoutes = connectionRows.isEmpty()
                ? Map.of()
                : networkRepository.findRouteIdsByStopAreas(connectionRows.stream().map(ConnectionRow::id).toList());
            List<Connection> connections = connectionRows.stream()
                .map(connection -> new Connection(connection.id(), connection.name(), connection.minTransferSeconds(),
                    toLineSummaries(connectionRoutes.getOrDefault(connection.id(), List.of()))))
                .toList();

            List<Entrance> entrances = networkRepository.findEntrances(id).stream()
                .map(entrance -> new Entrance(entrance.id(), entrance.code(), entrance.name(), entrance.lat(), entrance.lon(),
                    entrance.wheelchairBoarding()))
                .toList();

            List<String> routeIds = quayRows.stream().flatMap(quay -> quay.routeIds().stream()).distinct().toList();

            return new StopAreaDetail(row.id(), row.name(), row.lat(), row.lon(), aggregateWheelchairBoarding(quayRows),
                toLineSummaries(routeIds), quays, connections, entrances);
        }));
    }

    /**
     * Line with its stops per direction. Each direction lists its branches: trips are grouped by stop pattern and a
     * pattern included in a longer one (short turn, express service) is merged into it.
     */
    public Optional<LineDetail> getLineDetail(String lineId) {
        return lineDetailCache.get(lineId, id -> getLine(id).map(line -> {
            List<TripPatternRow> patterns = networkRepository.findTripPatterns(IDFMRoute.toRouteId(id));

            Map<Integer, List<TripPatternRow>> branchesByDirection = orientPatterns(patterns).stream()
                .collect(Collectors.groupingBy(TripPatternRow::directionId))
                .entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, e -> mergeIncludedPatterns(e.getValue())));

            Set<String> stopIds = new HashSet<>();
            Set<String> shapeIds = new HashSet<>();
            branchesByDirection.values().forEach(branches -> branches.forEach(branch -> {
                stopIds.addAll(branch.stopAreaIds());
                if (branch.shapeId() != null) {
                    shapeIds.add(branch.shapeId());
                }
            }));

            Map<String, StopAreaRow> stops = networkRepository.findStopAreas(stopIds);
            Map<String, String> shapes = networkRepository.findShapesAsGeoJson(shapeIds);

            List<LineDirection> directions = branchesByDirection.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(e -> new LineDirection(e.getKey(), e.getValue().stream()
                    .map(branch -> toBranch(branch, stops, shapes))
                    .toList()))
                .toList();

            return new LineDetail(line, directions);
        }));
    }

    public List<LineSummary> toLineSummaries(Collection<String> routeIds) {
        Map<String, LineSummary> lines = getLines();
        return routeIds.stream()
            .map(routeId -> lines.get(IDFMRoute.toLineId(routeId)))
            .filter(Objects::nonNull)
            .distinct()
            .sorted(LINE_ORDER)
            .toList();
    }

    private StopAreaSummary toSummary(StopAreaRow row, List<String> routeIds) {
        return new StopAreaSummary(row.id(), row.name(), row.lat(), row.lon(), row.distance(), toLineSummaries(routeIds));
    }

    private LineBranch toBranch(TripPatternRow pattern, Map<String, StopAreaRow> stops, Map<String, String> shapes) {
        // Each stop named after its quay, as on the line's maps: two quays of a stop area in a row are two stops
        List<StopRef> stopRefs = pattern.stops().stream()
            .filter(stop -> stops.containsKey(stop.stopAreaId()))
            .map(stop -> {
                StopAreaRow area = stops.get(stop.stopAreaId());
                return new StopRef(area.id(), stop.name() == null ? area.name() : stop.name(), area.lat(), area.lon());
            })
            .toList();

        // The destination stays the stop area's name, as the vehicles and timetables give it
        String headsign = pattern.stopAreaIds().reversed().stream()
            .map(stops::get)
            .filter(Objects::nonNull)
            .findFirst()
            .map(StopAreaRow::name)
            .orElse(pattern.headsign());
        List<double[]> shape = Optional.ofNullable(pattern.shapeId()).map(shapes::get).map(GeoJson::lineStringCoordinates).orElse(List.of());

        return new LineBranch(headsign, pattern.tripCount(), stopRefs, shape);
    }

    /**
     * GTFS direction_id is not always consistent (both ways of the RER A are in direction 0): each pattern gets
     * direction 0 if it runs the same way as the most frequent long pattern of direction 0, 1 if it runs the
     * opposite way, judged on their shared stops. Patterns sharing less than 2 stops with it keep their direction_id.
     */
    static List<TripPatternRow> orientPatterns(List<TripPatternRow> patterns) {
        Optional<TripPatternRow> reference = patterns.stream()
            .filter(p -> p.directionId() == 0)
            .max(Comparator.comparingInt((TripPatternRow p) -> p.stopAreaIds().size()).thenComparingInt(TripPatternRow::tripCount)
                // Same whatever the order of the rows
                .thenComparing(p -> String.join(",", p.stopAreaIds())));
        if (reference.isEmpty()) {
            return patterns;
        }

        Map<String, Integer> referenceIndex = new HashMap<>();
        List<String> referenceStops = reference.get().stopAreaIds();
        for (int i = 0; i < referenceStops.size(); i++) {
            referenceIndex.putIfAbsent(referenceStops.get(i), i);
        }

        return patterns.stream().map(pattern -> {
            List<Integer> positions = pattern.stopAreaIds().stream().map(referenceIndex::get).filter(Objects::nonNull).toList();
            if (positions.size() < 2 || positions.getFirst().equals(positions.getLast())) {
                return pattern;
            }
            int direction = positions.getFirst() < positions.getLast() ? 0 : 1;
            return new TripPatternRow(direction, pattern.stops(), pattern.tripCount(), pattern.shapeId(), pattern.headsign());
        }).toList();
    }

    /**
     * Merges stop patterns that only differ by skipped stops (express services, short turns) and keeps the others as
     * branches, most frequent first. A pattern is merged into a kept one when the stops they share are in the same
     * order and each stop missing from the kept one lies between two shared stops where the kept one has no stop of
     * its own: the kept pattern then gets the missing stops and the trips. A pattern starting or ending on stops the
     * kept one does not have, or taking another way between two shared stops, is another branch. Merging again until
     * nothing changes joins the patterns that a third one made compatible (two express services skipping different
     * stops, once the stopping service gave the branch all of them).
     */
    static List<TripPatternRow> mergeIncludedPatterns(List<TripPatternRow> patterns) {
        List<TripPatternRow> branches = mergeOnce(patterns);
        for (int count = patterns.size(); branches.size() < count; ) {
            count = branches.size();
            branches = mergeOnce(branches);
        }
        return branches;
    }

    private static List<TripPatternRow> mergeOnce(List<TripPatternRow> patterns) {
        List<TripPatternRow> sorted = patterns.stream()
            .sorted(Comparator.comparingInt((TripPatternRow p) -> p.stopAreaIds().size()).reversed()
                .thenComparing(Comparator.comparingInt(TripPatternRow::tripCount).reversed()))
            .toList();

        List<TripPatternRow> kept = new ArrayList<>();

        for (TripPatternRow pattern : sorted) {
            boolean merged = false;
            for (int i = 0; i < kept.size() && !merged; i++) {
                TripPatternRow branch = kept.get(i);
                List<PatternStop> stops = mergeStops(branch.stops(), pattern.stops());
                if (stops != null) {
                    kept.set(i, new TripPatternRow(branch.directionId(), stops, branch.tripCount() + pattern.tripCount(),
                        branch.shapeId(), branch.headsign()));
                    merged = true;
                }
            }

            if (!merged) {
                kept.add(pattern);
            }
        }

        kept.sort(Comparator.comparingInt(TripPatternRow::tripCount).reversed());
        return kept;
    }

    /**
     * @return the stops of {@code branch} with the stops of {@code pattern} it skips inserted, or null if
     * {@code pattern} is not a variant of {@code branch} (stops in another order, or starting/ending elsewhere)
     */
    private static List<PatternStop> mergeStops(List<PatternStop> branch, List<PatternStop> pattern) {
        // Compared by stop area: a pattern stopping at another quay of a stop area is still the same route
        Map<String, Integer> branchIndex = new HashMap<>();
        for (int i = 0; i < branch.size(); i++) {
            branchIndex.putIfAbsent(branch.get(i).stopAreaId(), i);
        }

        // Shared stops must keep the same order, the pattern must start and end on shared stops
        List<Integer> anchors = new ArrayList<>();
        int previous = -1;
        for (int j = 0; j < pattern.size(); j++) {
            Integer i = branchIndex.get(pattern.get(j).stopAreaId());
            if (i != null) {
                if (i <= previous) {
                    return null;
                }
                previous = i;
                anchors.add(j);
            }
        }
        if (anchors.isEmpty() || anchors.getFirst() != 0 || anchors.getLast() != pattern.size() - 1) {
            return null;
        }

        // Insert the stops of each gap that only the pattern serves. When both serve stops of their own between the
        // same two shared stops, they take two routes (the J via Conflans and via Poissy) or skip different stops
        // (RER C trains via Les Ardoines or via Vitry and Ivry): their order can't be told, so no merge.
        List<PatternStop> merged = new ArrayList<>(branch.subList(0, branchIndex.get(pattern.getFirst().stopAreaId()) + 1));
        for (int a = 1; a < anchors.size(); a++) {
            int from = anchors.get(a - 1);
            int to = anchors.get(a);
            int branchFrom = branchIndex.get(pattern.get(from).stopAreaId());
            int branchTo = branchIndex.get(pattern.get(to).stopAreaId());

            List<PatternStop> branchOwn = branch.subList(branchFrom + 1, branchTo);
            List<PatternStop> patternOwn = pattern.subList(from + 1, to);
            if (!branchOwn.isEmpty() && !patternOwn.isEmpty()) {
                return null;
            }
            merged.addAll(branchOwn);
            merged.addAll(patternOwn);
            merged.add(branch.get(branchTo));
        }
        merged.addAll(branch.subList(branchIndex.get(pattern.getLast().stopAreaId()) + 1, branch.size()));
        return merged;
    }

    private static short aggregateWheelchairBoarding(List<QuayRow> quays) {
        Set<Short> values = quays.stream().map(QuayRow::wheelchairBoarding).map(v -> v == null ? (short) 0 : v).collect(Collectors.toSet());
        return values.size() == 1 ? values.iterator().next() : 0;
    }

    private static LineSummary toLineSummary(RouteRow route, boolean replacement) {
        return new LineSummary(
            IDFMRoute.toLineId(route.routeId()),
            route.shortName(),
            route.longName(),
            TransportMode.fromGtfs(route.type(), route.agencyName(), route.shortName()),
            route.color(),
            route.textColor(),
            replacement);
    }

    /**
     * Natural order on line names: {@code 2 < 10}, {@code T3a < T3b < T4}, {@code N1 < N12}.
     */
    private static int compareLineNames(String a, String b) {
        if (a == null || b == null) {
            return a == null ? (b == null ? 0 : 1) : -1;
        }

        Matcher ma = LINE_NAME.matcher(a);
        Matcher mb = LINE_NAME.matcher(b);
        if (!ma.matches() || !mb.matches()) {
            return a.compareTo(b);
        }

        int prefix = ma.group(1).compareTo(mb.group(1));
        if (prefix != 0) {
            return prefix;
        }

        long na = ma.group(2).isEmpty() ? -1 : Long.parseLong(ma.group(2));
        long nb = mb.group(2).isEmpty() ? -1 : Long.parseLong(mb.group(2));
        if (na != nb) {
            return Long.compare(na, nb);
        }
        return ma.group(3).compareTo(mb.group(3));
    }
}
