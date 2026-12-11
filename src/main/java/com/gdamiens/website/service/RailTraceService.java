package com.gdamiens.website.service;

import com.gdamiens.website.client.RailTraceClient;
import com.gdamiens.website.client.RailTraceClient.RailTrace;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.exceptions.CustomException;
import com.gdamiens.website.model.IDFMRoute;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.repository.GuidedPaths;
import com.gdamiens.website.repository.RailTraceRepository;
import com.gdamiens.website.repository.RailTraceRepository.GapRow;
import com.gdamiens.website.supervision.TaskJournal;
import com.gdamiens.website.utils.ParisTime;
import com.gdamiens.website.utils.TtlCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * IDFM's traces of the rail network ({@link RailTraceClient}), from which the maps draw the metro, RER, train, tram and
 * cable car lines ({@link GuidedPaths}, after each GTFS import too). Imported when IDFM publishes a new version or on a
 * new day (checked every 6 h by {@code RailTraceWatcher}), or when an admin asks; the lines are drawn again at once. The
 * train lines whose traces miss a part of their way are told to the admins ({@link #gaps()}).
 */
@Service
public class RailTraceService {

    private static final Logger log = LoggerFactory.getLogger(RailTraceService.class);

    /** Background task of the journal (website-admin's TASKS) */
    public static final String TASK = "rail-traces";

    /**
     * Farther than this from its line's traces, a train's stop is on a section the traces lack: the GTFS puts it in the
     * middle of its station, up to 150 m from the tracks
     */
    static final int GAP_METERS = 300;

    private final RailTraceClient client;

    private final RailTraceRepository repository;

    private final GtfsImportService gtfsImportService;

    private final NetworkService networkService;

    private final TaskJournal tasks;

    private final ApplicationEventPublisher events;

    private final Clock clock;

    private final TtlCache<String, List<Gap>> gapsCache = new TtlCache<>(Duration.ofHours(6), 1);

    /** The Paris day of the last import since the start, null before it */
    private volatile LocalDate importedOn;

    /**
     * A train line the map draws without a part of its way
     *
     * @param stops  its stops far from the traces, the farthest first
     * @param meters how far the farthest one is, null when the traces don't have the line at all (drawn from the GTFS)
     */
    public record Gap(LineSummary line, List<String> stops, Integer meters) {
    }

    public RailTraceService(RailTraceClient client, RailTraceRepository repository, GtfsImportService gtfsImportService,
                            NetworkService networkService, TaskJournal tasks, ApplicationEventPublisher events, Clock clock) {
        this.client = client;
        this.repository = repository;
        this.gtfsImportService = gtfsImportService;
        this.networkService = networkService;
        this.tasks = tasks;
        this.events = events;
        this.clock = clock;
    }

    /**
     * Imports the traces when IDFM published a version not imported yet, or on a new day (a section opening that day, left
     * out before, and once after a restart), once the GTFS import running ends (a GTFS import draws the lines from the
     * traces too: never from traces about to change)
     */
    public void importNewVersion() {
        tasks.run(TASK, () -> {
            Optional<Instant> published = client.getDataDate();
            Optional<Instant> kept = repository.findVersion();
            if (published.isPresent() && kept.isPresent() && !published.get().isAfter(kept.get()) && today().equals(importedOn)) {
                return;
            }
            gtfsImportService.betweenImports(Duration.ofMinutes(30), () -> importTraces(published.orElseGet(clock::instant)))
                .orElseThrow(() -> new IllegalStateException("A GTFS import has been running for 30 min"));
        });
    }

    /**
     * Imports the traces now, whatever their version (an admin's request: refused while a GTFS import runs)
     *
     * @return how many sections
     */
    public int reload() {
        return gtfsImportService.betweenImports(Duration.ofSeconds(5),
                () -> tasks.run(TASK, () -> importTraces(client.getDataDate().orElseGet(clock::instant))))
            .orElseThrow(() -> new CustomException("A GTFS import is running: try again once it is over", HttpStatus.CONFLICT,
                "gtfs_import_running"));
    }

    private int importTraces(Instant version) {
        LocalDate today = today();
        List<RailTrace> traces = client.getTraces(today);
        int kept = repository.count();
        if (traces.isEmpty() || traces.size() < kept / 2) {
            throw new IllegalStateException("Only " + traces.size() + " rail traces against " + kept + " kept: the dataset looks broken");
        }
        repository.replace(traces, version);
        importedOn = today;
        log.info("{} rail traces of {} imported, lines drawn again", traces.size(), version);
        gapsCache.invalidateAll();
        events.publishEvent(new GuidedPathsBuiltEvent());
        return traces.size();
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(ParisTime.ZONE));
    }

    /** A new GTFS: its train lines and stops may be others */
    @EventListener(GtfsImportedEvent.class)
    public void onGtfsImported() {
        gapsCache.invalidateAll();
    }

    /**
     * @return the train lines (not the TER, which the maps leave out) with stops more than {@link #GAP_METERS} from their
     * traces, in the lines' order; none before the traces are imported
     */
    public List<Gap> gaps() {
        return gapsCache.get("all", key -> toGaps(repository.findGaps(GAP_METERS), networkService.getLines()));
    }

    /** One gap per line of [rows] the maps draw, its stops the farthest first */
    static List<Gap> toGaps(List<GapRow> rows, Map<String, LineSummary> lines) {
        Map<String, List<GapRow>> byRoute = new LinkedHashMap<>();
        rows.forEach(row -> byRoute.computeIfAbsent(row.routeId(), id -> new ArrayList<>()).add(row));
        List<Gap> gaps = new ArrayList<>();
        byRoute.forEach((routeId, stops) -> {
            LineSummary line = lines.get(IDFMRoute.toLineId(routeId));
            if (line == null || line.replacement() || line.mode() == TransportMode.TER) {
                return;
            }
            Double farthest = stops.getFirst().meters();
            gaps.add(new Gap(line, stops.stream().map(GapRow::stopName).distinct().toList(),
                farthest == null ? null : (int) Math.round(farthest)));
        });
        gaps.sort(Comparator.comparing(Gap::line, NetworkService.LINE_ORDER));
        return List.copyOf(gaps);
    }
}
