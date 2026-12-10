package com.gdamiens.website.controller;

import com.gdamiens.website.model.GtfsImport;
import com.gdamiens.website.repository.GtfsImportRepository;
import com.gdamiens.website.client.ApiQuota;
import com.gdamiens.website.client.PrimCircuitBreaker;
import com.gdamiens.website.configuration.Settings;
import com.gdamiens.website.controller.object.v2.LineTraffic;
import com.gdamiens.website.exceptions.CustomException;
import com.gdamiens.website.security.SecurityEvents;
import com.gdamiens.website.service.NetworkVehicleFeed;
import com.gdamiens.website.service.RailTraceService;
import com.gdamiens.website.service.RefreshTokenService;
import com.gdamiens.website.service.StopSearch;
import com.gdamiens.website.service.TrafficService;
import com.gdamiens.website.service.VehiclePacing;
import com.gdamiens.website.supervision.Alerts;
import com.gdamiens.website.supervision.DailySummary;
import com.gdamiens.website.supervision.LogJournal;
import com.gdamiens.website.supervision.TaskJournal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.lang.management.ManagementFactory;
import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

/** State of the service for its administrator: what to watch (supervision, alerts), and what to do by hand */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    /** A successful GTFS import older than this is a problem: IDFM publishes at least once a day */
    private static final Duration GTFS_MAX_AGE = Duration.ofHours(26);

    private final ApiQuota apiQuota;

    private final PrimCircuitBreaker circuitBreaker;

    private final GtfsImportRepository gtfsImportRepository;

    private final TrafficService trafficService;

    private final StopSearch stopSearch;

    private final RefreshTokenService refreshTokenService;

    private final SecurityEvents securityEvents;

    private final TaskJournal taskJournal;

    private final LogJournal logJournal;

    private final Settings settings;

    private final Alerts alerts;

    private final DailySummary dailySummary;

    private final NetworkVehicleFeed networkVehicleFeed;

    private final VehiclePacing vehiclePacing;

    private final RailTraceService railTraceService;

    public AdminController(ApiQuota apiQuota, PrimCircuitBreaker circuitBreaker, GtfsImportRepository gtfsImportRepository,
                           TrafficService trafficService, StopSearch stopSearch, RefreshTokenService refreshTokenService,
                           SecurityEvents securityEvents, TaskJournal taskJournal, LogJournal logJournal,
                           Settings settings, Alerts alerts, NetworkVehicleFeed networkVehicleFeed, VehiclePacing vehiclePacing,
                           DailySummary dailySummary, RailTraceService railTraceService) {
        this.railTraceService = railTraceService;
        this.networkVehicleFeed = networkVehicleFeed;
        this.vehiclePacing = vehiclePacing;
        this.settings = settings;
        this.alerts = alerts;
        this.dailySummary = dailySummary;
        this.taskJournal = taskJournal;
        this.logJournal = logJournal;
        this.securityEvents = securityEvents;
        this.apiQuota = apiQuota;
        this.circuitBreaker = circuitBreaker;
        this.gtfsImportRepository = gtfsImportRepository;
        this.trafficService = trafficService;
        this.stopSearch = stopSearch;
        this.refreshTokenService = refreshTokenService;
    }

    /**
     * @param lastGtfsSuccess   last successful GTFS import, null if none
     * @param lastGtfsImport    last GTFS import, whatever its outcome
     * @param gtfsStale         no successful import for {@link #GTFS_MAX_AGE}
     * @param trafficSnapshotAt   when the traffic was last fetched (disruptions_bulk, on demand, every 3 min while used),
     *                            null before
     * @param elevatorsSnapshotAt when the elevator status was last fetched (open data, on demand, every hour), null before
     * @param features          PRIM calls of the day per feature, by this server
     */
    public record Status(Instant now, Instant startedAt, List<ApiQuota.Usage> quotas, List<ApiQuota.FeatureUsage> features,
                         List<PrimCircuitBreaker.Status> prim,
                         GtfsImport lastGtfsSuccess, GtfsImport lastGtfsImport, boolean gtfsStale, Instant trafficSnapshotAt,
                         Instant elevatorsSnapshotAt) {
    }

    @GetMapping("/status")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Service state: PRIM quotas used today (all callers, guests, PRIM's own count), calls per feature, PRIM circuit breakers, GTFS imports, traffic and elevator snapshots",
        security = @SecurityRequirement(name = "Auth. Token"))
    public Status getStatus() {
        Instant now = Instant.now();
        GtfsImport lastSuccess = gtfsImportRepository.findLastSuccess().orElse(null);
        boolean stale = lastSuccess == null || lastSuccess.finishedAt() == null || lastSuccess.finishedAt().plus(GTFS_MAX_AGE).isBefore(now);
        return new Status(now, Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()), apiQuota.usage(),
            apiQuota.featureUsage(), circuitBreaker.status(), lastSuccess, gtfsImportRepository.findLast().orElse(null), stale,
            trafficService.snapshotTime().orElse(null), trafficService.elevatorsSnapshotTime().orElse(null));
    }

    /**
     * @param snapshotAt when the traffic shown was fetched, null before the first fetch (then no line)
     * @param lines      as {@code GET /api/v2/traffic} gives them
     */
    public record Traffic(Instant snapshotAt, List<LineTraffic> lines) {
    }

    @GetMapping("/traffic")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "The traffic as last fetched for the apps, never fetching it: reading it costs no disruptions_bulk call",
        security = @SecurityRequirement(name = "Auth. Token"))
    public Traffic getTraffic() {
        return new Traffic(trafficService.snapshotTime().orElse(null), trafficService.currentTraffic().orElse(List.of()));
    }

    @GetMapping("/tasks")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Background tasks since the start: runs, failures, last run and its duration, last success, last failure and its error",
        security = @SecurityRequirement(name = "Auth. Token"))
    public List<TaskJournal.TaskState> getTasks() {
        return taskJournal.tasks();
    }

    @GetMapping("/logs")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Warnings and errors logged since the start or the last clearing, grouped (logger, pattern, exception, place in the code) and per hour over 48 h",
        security = @SecurityRequirement(name = "Auth. Token"))
    public LogJournal.Logs getLogs() {
        return logJournal.logs();
    }

    /**
     * @param vehicles            the whole network's estimated-timetable snapshot
     * @param pacing              how often vehicles may be asked, against the day's quota
     * @param trafficSnapshotAt   the traffic's last fetch (disruptions_bulk), null before
     * @param elevatorsSnapshotAt the elevators' last fetch, null before
     */
    public record Realtime(NetworkVehicleFeed.Status vehicles, VehiclePacing.State pacing, Instant trafficSnapshotAt,
                           Instant elevatorsSnapshotAt) {
    }

    @GetMapping("/realtime")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Real time: the network's vehicle snapshot, the pacing of estimated-timetable against its quota, traffic and elevator fetches",
        security = @SecurityRequirement(name = "Auth. Token"))
    public Realtime getRealtime() {
        return new Realtime(networkVehicleFeed.status(), vehiclePacing.state(), trafficService.snapshotTime().orElse(null),
            trafficService.elevatorsSnapshotTime().orElse(null));
    }

    @GetMapping("/alerts")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "What needs a look now (worked out every minute), the alerts raised (two checks in a row) and the last raised and resolved ones",
        security = @SecurityRequirement(name = "Auth. Token"))
    public Alerts.State getAlerts() {
        return alerts.state();
    }

    /** @param hours null: until the alert is resolved */
    public record AlertMute(String id, Integer hours) {
    }

    @PostMapping("/actions/alert-mute")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Mutes an alert: not pushed to the phone for [hours] (1 to 168), or until resolved without hours; kept across restarts",
        security = @SecurityRequirement(name = "Auth. Token"))
    public Alerts.State muteAlert(@RequestBody AlertMute body, Principal principal) {
        if (body.hours() != null && (body.hours() < 1 || body.hours() > 168)) {
            throw new CustomException("hours goes from 1 to 168", HttpStatus.BAD_REQUEST, "invalid_mute");
        }
        Alerts.State state = alerts.mute(body.id(), body.hours() == null ? null : Duration.ofHours(body.hours()));
        securityEvents.adminAction(principal.getName(), "alert-mute", body.hours(), null);
        return state;
    }

    public record AlertId(String id) {
    }

    @PostMapping("/actions/alert-unmute")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Pushes a muted alert to the phone again", security = @SecurityRequirement(name = "Auth. Token"))
    public Alerts.State unmuteAlert(@RequestBody AlertId body, Principal principal) {
        Alerts.State state = alerts.unmute(body.id());
        securityEvents.adminAction(principal.getName(), "alert-unmute", null, null);
        return state;
    }

    @PostMapping("/actions/daily-summary")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Pushes the morning's summary of the day before now (count 1 when ntfy took it); its text in the answer",
        security = @SecurityRequirement(name = "Auth. Token"))
    public DailySummary.Sent sendDailySummary(Principal principal) {
        DailySummary.Sent sent = dailySummary.send();
        securityEvents.adminAction(principal.getName(), "daily-summary", sent.pushed() ? 1 : 0, null);
        return sent;
    }

    @PostMapping("/actions/alerts-test")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Pushes a test notification to ntfy (count 1 when ntfy took it, 0 otherwise or without ntfy)",
        security = @SecurityRequirement(name = "Auth. Token"))
    public ActionResult testAlerts(Principal principal) {
        return run(principal, "alerts-test", () -> new ActionResult(Instant.now(), alerts.sendTest() ? 1 : 0));
    }

    @GetMapping("/settings")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Settings an admin may change without a deployment: what the apps are told at start-up, guests' share, budgets, rate limits; with the configuration's value",
        security = @SecurityRequirement(name = "Auth. Token"))
    public List<Settings.Setting> getSettings() {
        return settings.all();
    }

    @GetMapping("/settings/history")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "The last 100 changes of the settings (value before and after, null for the configuration's), the latest first",
        security = @SecurityRequirement(name = "Auth. Token"))
    public List<Settings.Change> getSettingsHistory() {
        return settings.history(100);
    }

    public record SettingValue(JsonNode value) {
    }

    @PutMapping("/settings/{key}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Sets a setting now and from now on (400 invalid_setting for a wrong value; a budget or a rate limit starts everyone's counts again)",
        security = @SecurityRequirement(name = "Auth. Token"))
    public Settings.Setting setSetting(@PathVariable String key, @RequestBody SettingValue body, Principal principal) {
        Settings.Setting setting = settings.set(key, body.value());
        securityEvents.adminAction(principal.getName(), "setting:" + key, null, null);
        return setting;
    }

    @DeleteMapping("/settings/{key}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Gives a setting the configuration's value again", security = @SecurityRequirement(name = "Auth. Token"))
    public Settings.Setting resetSetting(@PathVariable String key, Principal principal) {
        Settings.Setting setting = settings.reset(key);
        securityEvents.adminAction(principal.getName(), "setting-reset:" + key, null, null);
        return setting;
    }

    /** What an action did: when, and how much (disruptions fetched, stop areas indexed, sessions deleted...) */
    public record ActionResult(Instant at, Integer count) {
    }

    @PostMapping("/actions/traffic")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Fetches the traffic now (one disruptions_bulk call) instead of waiting for its 3 min refresh",
        security = @SecurityRequirement(name = "Auth. Token"))
    public ActionResult reloadTraffic(Principal principal) {
        return run(principal, "traffic", () -> new ActionResult(trafficService.reloadTraffic(), null));
    }

    @PostMapping("/actions/elevators")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Fetches the elevator status now (open data) instead of waiting for its hourly refresh",
        security = @SecurityRequirement(name = "Auth. Token"))
    public ActionResult reloadElevators(Principal principal) {
        return run(principal, "elevators", () -> new ActionResult(trafficService.reloadElevators(), null));
    }

    @PostMapping("/actions/rail-traces")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Imports IDFM's rail traces now (open data, about 1 MB, whatever their version) and draws the metro, RER, "
        + "train, tram and cable car lines again from them (done when IDFM publishes a new version, checked every 6 h)",
        security = @SecurityRequirement(name = "Auth. Token"))
    public ActionResult reloadRailTraces(Principal principal) {
        return run(principal, "rail-traces", () -> new ActionResult(Instant.now(), railTraceService.reload()));
    }

    @PostMapping("/actions/search-index")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Builds the stop search index again (stop areas, their towns and lines; about 3 s)",
        security = @SecurityRequirement(name = "Auth. Token"))
    public ActionResult rebuildSearchIndex(Principal principal) {
        return run(principal, "search-index", () -> new ActionResult(Instant.now(), stopSearch.rebuild()));
    }

    @PostMapping("/actions/prim-circuits")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Closes the PRIM circuit breakers: the next calls go through even if PRIM failed lately",
        security = @SecurityRequirement(name = "Auth. Token"))
    public List<PrimCircuitBreaker.Status> resetPrimCircuits(Principal principal) {
        circuitBreaker.reset();
        securityEvents.adminAction(principal.getName(), "prim-circuits", null, null);
        return circuitBreaker.status();
    }

    @PostMapping("/actions/sessions-cleanup")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Deletes the expired sessions and the ones revoked over 7 days ago now (done every night at 4 h)",
        security = @SecurityRequirement(name = "Auth. Token"))
    public ActionResult cleanUpSessions(Principal principal) {
        return run(principal, "sessions-cleanup", () -> new ActionResult(Instant.now(), refreshTokenService.deleteObsoleteTokens()));
    }

    @PostMapping("/actions/logs-clear")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Forgets the warnings and errors logged so far (GET /api/admin/logs), once read",
        security = @SecurityRequirement(name = "Auth. Token"))
    public ActionResult clearLogs(Principal principal) {
        return run(principal, "logs-clear", () -> new ActionResult(Instant.now(), logJournal.clear()));
    }

    /** Runs an action, recorded in the server's journal of admin actions whatever its outcome */
    private ActionResult run(Principal principal, String action, Supplier<ActionResult> body) {
        try {
            ActionResult result = body.get();
            securityEvents.adminAction(principal.getName(), action, result.count(), null);
            return result;
        } catch (RuntimeException e) {
            securityEvents.adminAction(principal.getName(), action, null, e.getClass().getSimpleName());
            throw e;
        }
    }
}
