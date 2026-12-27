package com.gdamiens.website.supervision;

import com.gdamiens.website.client.ApiQuota;
import com.gdamiens.website.client.PrimCircuitBreaker;
import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.model.GtfsImport;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.repository.AdminStatsRepository;
import com.gdamiens.website.repository.GtfsImportRepository;
import com.gdamiens.website.security.SecurityEvents;
import com.gdamiens.website.service.AdminStatsService;
import com.gdamiens.website.service.GtfsImportService;
import com.gdamiens.website.service.RailTraceService;
import com.gdamiens.website.usage.TelemetryRecorder;
import com.gdamiens.website.utils.ParisTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.gdamiens.website.exceptions.CustomException;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * What needs an admin's look, worked out every minute from the state of the service (the thresholds website-admin
 * showed): GTFS and IDFM's rail traces, PRIM circuits and quotas, sites and certificates, disk and memory, security,
 * failing tasks, errors logged. An alert present at two checks in a row is raised (pushed to ntfy when {@code application.alerts.ntfy-url}
 * is set), and resolved once absent at two checks in a row: a single missed check notifies nobody. What ntfy doesn't
 * take is sent again at the next checks. The raised alerts and the last {@link #HISTORY} events live in memory.
 */
@Component
public class Alerts {

    private static final Logger log = LoggerFactory.getLogger(Alerts.class);

    static final int HISTORY = 100;

    /** The alerts' notifications' */
    private static final String TITLE = "Administration";

    /** Notifications ntfy didn't take kept to be sent again, the oldest given up beyond */
    static final int UNSENT = 20;

    /** Checks in a row before an alert is raised or resolved */
    static final int STREAK = 2;

    static final Duration GTFS_MAX_AGE = Duration.ofHours(26);

    /** Errors logged in the last hour that make an alert */
    public static final int ERRORS_PER_HOUR = 5;

    /** Refusals of a kind a day that make an alert (website-admin's SECURITY_EVENT_THRESHOLD) */
    static final int SECURITY_EVENTS_PER_DAY = 20;

    /** The apps' errors in a day (every device) that make an alert */
    static final int APP_ERRORS_PER_DAY = 50;

    /** Days an app error must not have been seen to be new */
    static final int APP_ERRORS_MEMORY = 90;

    /** The quotas' use measured over this while projecting the day's */
    static final Duration FORECAST_WINDOW = Duration.ofHours(1);

    /** Shortest measure to project from */
    static final Duration FORECAST_MIN = Duration.ofMinutes(30);

    private static final Duration PUBLISHED_VERSION_MAX_AGE = Duration.ofMinutes(15);

    static final Map<ApiQuota.Api, String> API_LABELS = Map.of(
        ApiQuota.Api.STOP_MONITORING, "Prochains passages",
        ApiQuota.Api.ESTIMATED_TIMETABLE, "Véhicules",
        ApiQuota.Api.NAVITIA, "Calculateur Navitia",
        ApiQuota.Api.DISRUPTIONS_BULK, "Info trafic");

    static final Map<SecurityEvents.Kind, String> SECURITY_LABELS = Map.of(
        SecurityEvents.Kind.GOOGLE_TOKEN_REFUSED, "Connexions Google refusées",
        SecurityEvents.Kind.REFRESH_TOKEN_REFUSED, "Sessions refusées",
        SecurityEvents.Kind.REFRESH_TOKEN_REUSED, "Sessions réutilisées (probablement volées)",
        SecurityEvents.Kind.API_TOKEN_REFUSED, "Jetons d'API refusés",
        SecurityEvents.Kind.JWT_REFUSED, "Jetons d'accès falsifiés",
        SecurityEvents.Kind.ACCESS_DENIED, "Accès refusés",
        SecurityEvents.Kind.AUTH_RATE_LIMITED, "Connexions limitées");

    static final Map<String, String> TASK_LABELS = Map.ofEntries(
        Map.entry("gtfs-watch", "la surveillance du GTFS"),
        Map.entry(RailTraceService.TASK, "l'import des tracés IDFM"),
        Map.entry("vehicles-network", "les véhicules du réseau"),
        Map.entry("traffic", "l'info trafic"),
        Map.entry("elevators", "les ascenseurs"),
        Map.entry("pages-log", "la lecture du journal des pages"),
        Map.entry("quota-save", "l'enregistrement des quotas"),
        Map.entry("usage-close-days", "la clôture des statistiques du jour"),
        Map.entry("sessions-cleanup", "la purge des sessions"),
        Map.entry("sites-check", "la vérification des sites"),
        Map.entry("daily-summary", "le résumé du matin"));

    /**
     * @param id    stable ({@code site-down:https://…}): the same problem keeps it from check to check
     * @param kind  {@code gtfs}, {@code prim}, {@code quota}, {@code site}, {@code certificate}, {@code machine},
     *              {@code security}, {@code task}, {@code logs}: the page that tells more
     * @param since first check that found it, of this streak
     */
    public record Alert(String id, String kind, String tone, String text, Instant since, Mute mute) {
    }

    /**
     * An alert an admin muted: raised and resolved without being pushed to the phone
     *
     * @param until null: until the alert is resolved
     */
    public record Mute(String id, Instant at, Instant until) {
    }

    /** Longest mute with an end */
    static final Duration MAX_MUTE = Duration.ofDays(7);

    /** @param resolved the alert is gone, else raised */
    public record Event(Instant at, String id, String tone, String text, boolean resolved) {
    }

    /**
     * @param alerts   what is wrong now, worst first
     * @param raised   the ids raised (found at {@link #STREAK} checks in a row) and not resolved
     * @param notifies whether raised and resolved alerts are pushed to ntfy
     */
    public record State(Instant checkedAt, List<Alert> alerts, Set<String> raised, List<Event> history, boolean notifies, List<Mute> mutes,
                        List<Forecast> forecasts) {
    }

    /**
     * A quota's day at the pace of the last hour
     *
     * @param perHour   calls per hour over the last hour, null until measured over {@link #FORECAST_MIN}
     * @param projected the calls by midnight (Paris) at that pace, null with it
     * @param exhaustedAt when the limit is reached at that pace, null when not today
     */
    public record Forecast(ApiQuota.Api api, int used, int limit, Integer perHour, Integer projected, Instant exhaustedAt) {
    }

    private record Sample(Instant at, int used) {
    }

    /** @param untold raised and resolved before anything could be sent: told at once */
    private record Unsent(Event event, boolean untold) {
    }

    /** What became of a notification: a {@link #REFUSED} one would be again */
    private enum Outcome { TAKEN, REFUSED, NO_ANSWER }

    private record Found(String id, String kind, String tone, String text) {
    }

    private final GtfsImportRepository gtfsImportRepository;

    private final GtfsImportService gtfsImportService;

    private final PrimCircuitBreaker circuitBreaker;

    private final ApiQuota apiQuota;

    private final AdminStatsService adminStatsService;

    private final AdminStatsRepository adminStatsRepository;

    private final TaskJournal taskJournal;

    private final LogJournal logJournal;

    private final ApplicationProperties.Alerts settings;

    private final Clock clock;

    private final NamedParameterJdbcTemplate jdbc;

    private final Map<String, Mute> mutes = new LinkedHashMap<>();

    private final TelemetryRecorder telemetry;

    private final RailTraceService railTraceService;

    private final Map<ApiQuota.Api, Deque<Sample>> samples = new HashMap<>();

    private volatile List<Forecast> forecasts = List.of();

    /** The app errors seen before {@link #errorsDay} ({@code <type>@<where>}), null without telemetry before it */
    private Set<String> errorsBefore;

    private LocalDate errorsDay;

    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private final Map<String, Instant> since = new HashMap<>();

    private final Map<String, Integer> present = new HashMap<>();

    private final Map<String, Integer> absent = new HashMap<>();

    private final Map<String, Found> raised = new LinkedHashMap<>();

    private final Deque<Event> history = new ArrayDeque<>();

    /** In the order they happened */
    private final Deque<Unsent> unsent = new ArrayDeque<>();

    /** Held by the check going on, not the lock of what the page reads: a site or the GTFS dataset may not answer for seconds */
    private final Object finding = new Object();

    /** One notification at a time, in order, without the lock: ntfy may not answer for 10 s */
    private final ExecutorService sender = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());

    private List<Alert> current = List.of();

    private Instant checkedAt;

    private Instant publishedAt;

    private Instant published;

    /** Held by the scheduled check going on: the next one may come before it ends */
    private final ReentrantLock checking = new ReentrantLock();

    public Alerts(GtfsImportRepository gtfsImportRepository, GtfsImportService gtfsImportService, PrimCircuitBreaker circuitBreaker,
                  ApiQuota apiQuota, AdminStatsService adminStatsService, AdminStatsRepository adminStatsRepository, TaskJournal taskJournal,
                  LogJournal logJournal, ApplicationProperties properties, Clock clock, NamedParameterJdbcTemplate jdbc,
                  TelemetryRecorder telemetry, RailTraceService railTraceService) {
        this.railTraceService = railTraceService;
        this.gtfsImportRepository = gtfsImportRepository;
        this.gtfsImportService = gtfsImportService;
        this.circuitBreaker = circuitBreaker;
        this.apiQuota = apiQuota;
        this.adminStatsService = adminStatsService;
        this.adminStatsRepository = adminStatsRepository;
        this.taskJournal = taskJournal;
        this.logJournal = logJournal;
        this.settings = properties.getAlerts();
        this.clock = clock;
        this.jdbc = jdbc;
        this.telemetry = telemetry;
    }

    /** The mutes kept across restarts */
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void loadMutes() {
        try {
            jdbc.query("SELECT alert_id, muted_at, until FROM public.alert_mute", Map.of(), rs -> {
                Timestamp until = rs.getTimestamp(3);
                mutes.put(rs.getString(1), new Mute(rs.getString(1), rs.getTimestamp(2).toInstant(), until == null ? null : until.toInstant()));
            });
        } catch (DataAccessException e) {
            log.warn("Alert mutes not read: {}", e.getMessage());
        }
    }

    /**
     * Mutes an alert: no notification for it during [duration], or until it is resolved when null
     *
     * @throws CustomException 400 for a duration not positive or longer than {@link #MAX_MUTE}
     */
    public synchronized State mute(String id, Duration duration) {
        Instant now = clock.instant();
        Instant until = duration == null ? null : now.plus(duration);
        if (id == null || id.isBlank() || id.length() > 300) {
            throw new CustomException("An alert id is needed", HttpStatus.BAD_REQUEST, "invalid_mute");
        }
        if (until != null && (!until.isAfter(now) || until.isAfter(now.plus(MAX_MUTE)))) {
            throw new CustomException("A mute ends within 7 days", HttpStatus.BAD_REQUEST, "invalid_mute");
        }
        Mute mute = new Mute(id, now, until);
        jdbc.update("""
                INSERT INTO public.alert_mute (alert_id, muted_at, until) VALUES (:id, :at, :until)
                ON CONFLICT (alert_id) DO UPDATE SET muted_at = EXCLUDED.muted_at, until = EXCLUDED.until""",
            new MapSqlParameterSource("id", id).addValue("at", Timestamp.from(now)).addValue("until", until == null ? null : Timestamp.from(until)));
        mutes.put(id, mute);
        current = current.stream().map(alert -> alert.id().equals(id) ? withMute(alert) : alert).toList();
        return snapshot();
    }

    /** Pushes the alert to the phone again */
    public synchronized State unmute(String id) {
        removeMute(id);
        current = current.stream().map(alert -> alert.id().equals(id) ? withMute(alert) : alert).toList();
        return snapshot();
    }

    private void removeMute(String id) {
        if (mutes.remove(id) != null) {
            jdbc.update("DELETE FROM public.alert_mute WHERE alert_id = :id", new MapSqlParameterSource("id", id));
        }
    }

    private Alert withMute(Alert alert) {
        return new Alert(alert.id(), alert.kind(), alert.tone(), alert.text(), alert.since(), mutes.get(alert.id()));
    }

    private boolean muted(String id) {
        return mutes.containsKey(id);
    }

    /**
     * On a thread of its own ({@code GtfsUpdateWatcher}): ntfy or the GTFS dataset may not answer for a while. Half a
     * minute after the sites' check, so that two checks in a row never read the same one.
     */
    @Scheduled(initialDelay = 120, fixedRate = 60, timeUnit = TimeUnit.SECONDS)
    public void scheduledCheck() {
        if (!checking.tryLock()) {
            return;
        }
        try {
            taskJournal.run("alerts", this::check);
        } finally {
            checking.unlock();
        }
    }

    /** Works out what is wrong now, raises and resolves alerts, over once their notifications are sent */
    public State check() {
        State state = workOut();
        CompletableFuture.runAsync(this::sendUnsent, sender).join();
        return state;
    }

    private State workOut() {
        synchronized (finding) {
            return apply(find(clock.instant()));
        }
    }

    private synchronized State apply(List<Found> found) {
        Instant now = clock.instant();
        for (Mute mute : List.copyOf(mutes.values())) {
            if (mute.until() != null && !mute.until().isAfter(now)) {
                removeMute(mute.id());
            }
        }
        Map<String, Found> byId = new LinkedHashMap<>();
        found.forEach(alert -> byId.putIfAbsent(alert.id(), alert));

        for (Found alert : byId.values()) {
            since.putIfAbsent(alert.id(), now);
            absent.remove(alert.id());
            int streak = present.merge(alert.id(), 1, Integer::sum);
            Found before = raised.get(alert.id());
            if (streak >= STREAK && (before == null || !before.tone().equals(alert.tone()) && "bad".equals(alert.tone()))) {
                raised.put(alert.id(), alert);
                event(new Event(now, alert.id(), alert.tone(), alert.text(), false));
            } else if (before != null) {
                raised.put(alert.id(), alert);
            }
        }
        for (String id : List.copyOf(present.keySet())) {
            if (!byId.containsKey(id)) {
                present.remove(id);
                since.remove(id);
            }
        }
        for (String id : List.copyOf(raised.keySet())) {
            if (!byId.containsKey(id) && absent.merge(id, 1, Integer::sum) >= STREAK) {
                Found gone = raised.remove(id);
                absent.remove(id);
                event(new Event(now, id, gone.tone(), gone.text(), true));
                Mute mute = mutes.get(id);
                if (mute != null && mute.until() == null) {
                    removeMute(id);
                }
            }
        }
        current = byId.values().stream()
            .map(alert -> new Alert(alert.id(), alert.kind(), alert.tone(), alert.text(), since.get(alert.id()), mutes.get(alert.id())))
            .sorted(Comparator.comparing((Alert alert) -> "bad".equals(alert.tone()) ? 0 : 1))
            .toList();
        checkedAt = now;
        return snapshot();
    }

    /**
     * The last check, whether another is going on or not; a new one when the last is over two minutes old (none is
     * scheduled: the tests), its notifications not waited for
     */
    public State state() {
        State state = lastCheck();
        if (state != null) {
            return state;
        }
        synchronized (finding) {
            // Made meanwhile?
            state = lastCheck();
            if (state == null) {
                state = workOut();
                sender.execute(this::sendUnsent);
            }
            return state;
        }
    }

    private synchronized State lastCheck() {
        return checkedAt == null || checkedAt.isBefore(clock.instant().minus(Duration.ofMinutes(2))) ? null : snapshot();
    }

    private State snapshot() {
        return new State(checkedAt, current, Set.copyOf(raised.keySet()), List.copyOf(history), !settings.getNtfyUrl().isBlank(),
            List.copyOf(mutes.values()), forecasts);
    }

    /**
     * Sends a notification to check that they arrive
     *
     * @return whether ntfy took it
     */
    public boolean sendTest() {
        return push(TITLE, "Notification de test de l'administration : les alertes arriveront ici.", "default", "test_tube");
    }

    private void event(Event event) {
        history.addFirst(event);
        while (history.size() > HISTORY) {
            history.removeLast();
        }
        log.info("Alert {} {}: {}", event.resolved() ? "resolved" : "raised", event.id(), event.text());
        boolean untold = event.resolved() && unsent.removeIf(waiting -> waiting.event().id().equals(event.id()) && !waiting.event().resolved());
        if (muted(event.id())) {
            return;
        }
        unsent.addLast(new Unsent(event, untold));
    }

    /** Sends the notifications waiting, in order, up to the first one ntfy doesn't take ({@link #sender} only) */
    private void sendUnsent() {
        for (Unsent next = nextUnsent(); next != null; next = nextUnsent()) {
            Outcome outcome = notify(next);
            synchronized (this) {
                if (outcome == Outcome.NO_ANSWER) {
                    while (unsent.size() > UNSENT) {
                        unsent.removeFirst();
                    }
                    return;
                }
                // Maybe gone already: resolved while it was sent
                unsent.remove(next);
            }
        }
    }

    /** The first notification waiting, the muted ones forgotten, null when there is none */
    private synchronized Unsent nextUnsent() {
        unsent.removeIf(waiting -> muted(waiting.event().id()));
        return unsent.peekFirst();
    }

    private Outcome notify(Unsent notification) {
        Event event = notification.event();
        if (event.resolved()) {
            return post(TITLE, notification.untold() ? event.text() + " (résolu)" : "Résolu : " + event.text(), "low", "white_check_mark");
        }
        boolean bad = "bad".equals(event.tone());
        return post(TITLE, event.text(), bad ? "high" : "default", bad ? "rotating_light" : "warning");
    }

    /**
     * Pushes [text] to the phone, without an alert
     *
     * @return whether ntfy took it
     */
    public boolean push(String title, String text, String priority, String tags) {
        return post(title, text, priority, tags) == Outcome.TAKEN;
    }

    /**
     * [text] as an HTTP header value: as it is when ASCII, else RFC 2047 encoded ({@code =?UTF-8?B?…?=}), which ntfy
     * decodes. Java sends a header's characters as single bytes: "Résumé" arrived as "R�sum�".
     */
    static String headerText(String text) {
        if (text.chars().allMatch(c -> c >= 0x20 && c < 0x7F)) {
            return text;
        }
        return "=?UTF-8?B?" + Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)) + "?=";
    }

    private Outcome post(String title, String text, String priority, String tags) {
        String url = settings.getNtfyUrl();
        if (url == null || url.isBlank()) {
            return Outcome.REFUSED;
        }
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Title", headerText(title))
                .header("Priority", priority)
                .header("Tags", tags)
                .header("Click", settings.getAdminUrl())
                .POST(HttpRequest.BodyPublishers.ofString(text, StandardCharsets.UTF_8));
            if (!settings.getNtfyToken().isBlank()) {
                request.header("Authorization", "Bearer " + settings.getNtfyToken());
            }
            HttpResponse<Void> response = httpClient.send(request.build(), HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() >= 300) {
                log.warn("Alert not pushed: ntfy answered {}", response.statusCode());
                // Its limit reached (429) or down: later. A topic or a token it doesn't want: never
                return response.statusCode() == 429 || response.statusCode() >= 500 ? Outcome.NO_ANSWER : Outcome.REFUSED;
            }
            return Outcome.TAKEN;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.NO_ANSWER;
        } catch (Exception e) {
            log.warn("Alert not pushed: {}", e.getClass().getSimpleName());
            return Outcome.NO_ANSWER;
        }
    }

    private List<Found> find(Instant now) {
        List<Found> found = new ArrayList<>();
        gtfs(now, found);
        railTraces(found);
        prim(found);
        forecast(now, found);
        sites(now, found);
        machine(found);
        security(found);
        tasks(found);
        logs(now, found);
        appErrors(now, found);
        return found;
    }

    private void gtfs(Instant now, List<Found> found) {
        GtfsImport success = gtfsImportRepository.findLastSuccess().orElse(null);
        if (success == null || success.finishedAt() == null || success.finishedAt().plus(GTFS_MAX_AGE).isBefore(now)) {
            found.add(new Found("gtfs-stale", "gtfs", "bad", "Aucun import GTFS réussi depuis plus de 26 h"));
        }
        gtfsImportRepository.findLast().filter(last -> GtfsImport.FAILED.equals(last.status())).ifPresent(last ->
            found.add(new Found("gtfs-failed", "gtfs", "warn", "Le dernier import GTFS a échoué : "
                + (last.error() == null ? "erreur inconnue" : last.error()))));
        try {
            LocalDate until = adminStatsRepository.calendar().until();
            LocalDate today = LocalDate.ofInstant(now, ParisTime.ZONE);
            if (until != null && ChronoUnit.DAYS.between(today, until) < 7) {
                found.add(new Found("gtfs-calendar", "gtfs", "warn", "Les horaires du GTFS s'arrêtent le " + until));
            }
        } catch (RuntimeException e) {
            // No GTFS yet: the stale import says it
        }
        if (publishedAt == null || publishedAt.isBefore(now.minus(PUBLISHED_VERSION_MAX_AGE))) {
            published = gtfsImportService.publishedVersion().orElse(null);
            publishedAt = now;
        }
        Instant imported = success == null ? null : success.feedDate();
        if (published != null && imported != null && published.isAfter(imported) && published.isBefore(now.minus(Duration.ofHours(2)))) {
            found.add(new Found("gtfs-not-imported", "gtfs", "warn", "Une version du GTFS publiée depuis plus de 2 h n'est pas importée"));
        }
    }

    /** The train lines the map draws without a part of their way: IDFM's traces lack it (one alert per line) */
    private void railTraces(List<Found> found) {
        try {
            for (RailTraceService.Gap gap : railTraceService.gaps()) {
                found.add(new Found("rail-trace:" + gap.line().id(), "gtfs", "warn", railTraceText(gap)));
            }
        } catch (RuntimeException e) {
            // No GTFS yet, or the database out of reach: the other alerts say it
        }
    }

    /** {@code Tracés IDFM : le RER E passe à 4,2 km de Vaires - Torcy, que la carte ne relie pas} */
    static String railTraceText(RailTraceService.Gap gap) {
        boolean rer = gap.line().mode() == TransportMode.RER;
        String line = (rer ? "le RER " : "la ligne ") + gap.line().name();
        if (gap.meters() == null) {
            return "Tracés IDFM : " + line + " n'y est pas, la carte " + (rer ? "le" : "la") + " dessine d'après le GTFS";
        }
        int others = gap.stops().size() - 1;
        String distance = gap.meters() < 1000 ? gap.meters() + " m" : String.format(Locale.FRANCE, "%.1f km", gap.meters() / 1000.0);
        return "Tracés IDFM : " + line + " passe à " + distance + " de " + gap.stops().getFirst()
            + (others == 0 ? "" : others == 1 ? " (et 1 autre arrêt)" : " (et " + others + " autres arrêts)")
            + ", que la carte ne relie pas";
    }

    private void prim(List<Found> found) {
        for (PrimCircuitBreaker.Status circuit : circuitBreaker.status()) {
            String label = API_LABELS.getOrDefault(circuit.api(), circuit.api().name());
            if (circuit.state() == PrimCircuitBreaker.State.OPEN) {
                found.add(new Found("prim-open:" + circuit.api(), "prim", "bad", label + " (PRIM) ne répond plus"
                    + (circuit.lastError() == null ? "" : " : " + circuit.lastError())));
            }
        }
        for (ApiQuota.Usage quota : apiQuota.usage()) {
            String label = API_LABELS.getOrDefault(quota.api(), quota.api().name());
            double ratio = quota.limit() > 0 ? (double) quota.used() / quota.limit() : 0;
            if (ratio >= 0.75) {
                found.add(new Found("quota:" + quota.api(), "quota", ratio >= 0.9 ? "bad" : "warn",
                    label + " : " + Math.round(ratio * 100) + " % du quota utilisable aujourd'hui"));
            }
            if (quota.guestLimit() > 0 && (double) quota.guestUsed() / quota.guestLimit() >= 0.9) {
                found.add(new Found("guest-quota:" + quota.api(), "quota", "warn", label + " : la part des invités est presque épuisée"));
            }
        }
    }

    private void sites(Instant now, List<Found> found) {
        for (AdminStatsService.SiteCheck site : adminStatsService.sites().sites()) {
            String name = site.url().replaceFirst("^https?://", "").replaceFirst("/$", "");
            if (site.status() == null) {
                found.add(new Found("site-down:" + site.url(), "site", "bad", name + " ne répond pas"
                    + (site.error() == null ? "" : " (" + site.error() + ")")));
            } else if (site.status() >= 400) {
                found.add(new Found("site-status:" + site.url(), "site", site.status() >= 500 ? "bad" : "warn",
                    name + " répond " + site.status()));
            }
            if (site.certificateExpiry() != null) {
                long days = Duration.between(now, site.certificateExpiry()).toDays();
                if (days < 21) {
                    found.add(new Found("certificate:" + site.url(), "certificate", days < 7 ? "bad" : "warn",
                        "Le certificat de " + name + " expire dans " + Math.max(0, days) + " jour" + (days > 1 ? "s" : "")));
                }
            }
        }
    }

    /** Nothing while an import fills the disk: it had the room to start, and gives it back once over */
    static Optional<String> diskText(long free, long needed, boolean fillingDisk) {
        if (fillingDisk || free >= needed) {
            return Optional.empty();
        }
        return Optional.of("Moins de " + needed / (1024L * 1024 * 1024) + " Go libres sur le disque : l'import GTFS sera refusé");
    }

    private void machine(List<Found> found) {
        AdminStatsService.SystemInfo system = adminStatsService.system();
        diskText(system.diskFree(), system.diskNeeded(), gtfsImportService.isFillingDisk())
            .ifPresent(text -> found.add(new Found("disk", "machine", "warn", text)));
        if (system.heapMax() > 0 && (double) system.heapUsed() / system.heapMax() >= 0.9) {
            found.add(new Found("memory", "machine", "warn", "Mémoire de la JVM : "
                + Math.round(100.0 * system.heapUsed() / system.heapMax()) + " % utilisée"));
        }
    }

    private void security(List<Found> found) {
        AdminStatsService.Security security = adminStatsService.security();
        if (security.access().admins() > security.adminEmails()) {
            found.add(new Found("admins", "security", "bad", security.access().admins() + " comptes administrateurs pour "
                + security.adminEmails() + " adresse(s) prévue(s)"));
        }
        for (SecurityEvents.Count count : security.events()) {
            if (count.today() == 0) {
                continue;
            }
            String text = SECURITY_LABELS.getOrDefault(count.kind(), count.kind().name()) + " : " + count.today() + " aujourd'hui";
            if (count.kind() == SecurityEvents.Kind.REFRESH_TOKEN_REUSED) {
                found.add(new Found("security:" + count.kind(), "security", "bad", text));
            } else if (count.kind() == SecurityEvents.Kind.AUTH_RATE_LIMITED || count.today() >= SECURITY_EVENTS_PER_DAY) {
                found.add(new Found("security:" + count.kind(), "security", "warn", text));
            }
        }
        if (security.access().apiTokensExpiringSoon() > 0) {
            found.add(new Found("api-tokens", "security", "warn",
                security.access().apiTokensExpiringSoon() + " jeton(s) d'API expire(nt) dans moins de 30 jours"));
        }
    }

    private void tasks(List<Found> found) {
        for (TaskJournal.TaskState task : taskJournal.tasks()) {
            if (task.lastFailure() != null && (task.lastSuccess() == null || task.lastFailure().isAfter(task.lastSuccess()))) {
                found.add(new Found("task:" + task.task(), "task", "warn", "Échec de " + TASK_LABELS.getOrDefault(task.task(), task.task())
                    + (task.lastError() == null ? "" : " : " + task.lastError())));
            }
        }
    }

    private void logs(Instant now, List<Found> found) {
        Instant hourAgo = now.minus(Duration.ofHours(1)).truncatedTo(ChronoUnit.HOURS);
        int errors = logJournal.logs().perHour().stream().filter(hour -> !hour.hour().isBefore(hourAgo)).mapToInt(LogJournal.Hour::errors).sum();
        if (errors >= ERRORS_PER_HOUR) {
            found.add(new Found("logs", "logs", "warn", errors + " erreurs journalisées depuis une heure"));
        }
    }

    /** Projects each quota's day at the pace of the last hour; alerts when it runs out before midnight */
    private void forecast(Instant now, List<Found> found) {
        Instant midnight = LocalDate.ofInstant(now, ParisTime.ZONE).plusDays(1).atStartOfDay(ParisTime.ZONE).toInstant();
        List<Forecast> next = new ArrayList<>();
        for (ApiQuota.Usage quota : apiQuota.usage()) {
            Deque<Sample> measures = samples.computeIfAbsent(quota.api(), api -> new ArrayDeque<>());
            if (!measures.isEmpty() && (measures.peekLast().used() > quota.used()
                || !LocalDate.ofInstant(measures.peekLast().at(), ParisTime.ZONE).equals(LocalDate.ofInstant(now, ParisTime.ZONE)))) {
                // A new day: the counts start again
                measures.clear();
            }
            measures.addLast(new Sample(now, quota.used()));
            while (measures.size() > 1 && measures.peekFirst().at().isBefore(now.minus(FORECAST_WINDOW))) {
                measures.removeFirst();
            }
            Forecast forecast = project(quota.api(), quota.used(), quota.limit(), measures.peekFirst().at(), measures.peekFirst().used(), now,
                midnight);
            next.add(forecast);
            Instant exhaustedAt = forecast.exhaustedAt();
            double ratio = quota.limit() > 0 ? (double) quota.used() / quota.limit() : 0;
            // The vehicles' quota is earned through the day (VehiclePacing): its pace never runs it out
            if (exhaustedAt != null && ratio < 0.75 && quota.api() != ApiQuota.Api.ESTIMATED_TIMETABLE) {
                found.add(new Found("quota-forecast:" + quota.api(), "quota", "warn", API_LABELS.getOrDefault(quota.api(), quota.api().name())
                    + " : au rythme de la dernière heure, quota épuisé vers "
                    + exhaustedAt.atZone(ParisTime.ZONE).toLocalTime().truncatedTo(ChronoUnit.MINUTES)));
            }
        }
        forecasts = List.copyOf(next);
    }

    /** The day of a quota used [used] times now and [usedThen] at [then], at that pace until [midnight] */
    static Forecast project(ApiQuota.Api api, int used, int limit, Instant then, int usedThen, Instant now, Instant midnight) {
        Duration measured = Duration.between(then, now);
        if (measured.compareTo(FORECAST_MIN) < 0) {
            return new Forecast(api, used, limit, null, null, null);
        }
        double perSecond = (double) (used - usedThen) / measured.toSeconds();
        int projected = used + (int) Math.round(perSecond * Duration.between(now, midnight).toSeconds());
        Instant exhaustedAt = perSecond <= 0 || used >= limit ? null : now.plusSeconds((long) ((limit - used) / perSecond));
        if (exhaustedAt != null && !exhaustedAt.isBefore(midnight)) {
            exhaustedAt = null;
        }
        return new Forecast(api, used, limit, (int) Math.round(perSecond * 3600), projected, exhaustedAt);
    }

    /** Many app errors today, or one never seen in the last {@link #APP_ERRORS_MEMORY} days (an update brought it) */
    private void appErrors(Instant now, List<Found> found) {
        LocalDate today = LocalDate.ofInstant(now, ParisTime.ZONE);
        Map<String, Long> errors;
        try {
            // Again each day, and while the apps had sent nothing before
            if (!today.equals(errorsDay) || errorsBefore == null) {
                errorsBefore = telemetry.errorsBefore(today, APP_ERRORS_MEMORY);
                errorsDay = today;
            }
            errors = telemetry.errorsOn(today);
        } catch (DataAccessException e) {
            return;
        }
        long total = errors.values().stream().mapToLong(Long::longValue).sum();
        if (total >= APP_ERRORS_PER_DAY) {
            found.add(new Found("app-errors", "app", "warn", total + " erreurs de l'app aujourd'hui (tous appareils)"));
        }
        if (errorsBefore == null) {
            return;
        }
        // The most frequent first
        List<String> fresh = errors.entrySet().stream().filter(error -> !errorsBefore.contains(TelemetryRecorder.errorKey(error.getKey())))
            .sorted(Map.Entry.<String, Long>comparingByValue().reversed()).map(Map.Entry::getKey).toList();
        if (!fresh.isEmpty()) {
            String first = fresh.getFirst();
            String key = TelemetryRecorder.errorKey(first);
            int at = key.indexOf('@');
            found.add(new Found("app-errors-new", "app", "warn", "Nouvelle erreur de l'app : " + key.substring(0, at) + " à " + key.substring(at + 1)
                + " (version " + TelemetryRecorder.errorVersion(first) + ")" + (fresh.size() > 1 ? " et " + (fresh.size() - 1) + " autre(s)" : "")));
        }
    }
}
