package com.gdamiens.website.service;

import com.gdamiens.website.client.ApiQuota;
import com.gdamiens.website.configuration.AppVersion;
import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.model.GtfsImport;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.repository.AdminStatsRepository;
import com.gdamiens.website.repository.AdminStatsRepository.AccountCounts;
import com.gdamiens.website.repository.AdminStatsRepository.Calendar;
import com.gdamiens.website.repository.AdminStatsRepository.DatabaseInfo;
import com.gdamiens.website.repository.AdminStatsRepository.DayCount;
import com.gdamiens.website.repository.AdminStatsRepository.FavoriteTarget;
import com.gdamiens.website.repository.AdminStatsRepository.GroupCount;
import com.gdamiens.website.repository.AdminStatsRepository.QuotaDay;
import com.gdamiens.website.repository.AdminStatsRepository.TableSize;
import com.gdamiens.website.repository.GtfsImportRepository;
import com.gdamiens.website.repository.NetworkRepository;
import com.gdamiens.website.security.SecurityEvents;
import com.gdamiens.website.supervision.Availability;
import com.gdamiens.website.supervision.TaskJournal;
import com.gdamiens.website.usage.TelemetryRecorder;
import com.gdamiens.website.usage.UsageRecorder;
import com.gdamiens.website.utils.ParisTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.info.BuildProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.net.ssl.SSLSession;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Usage statistics of the administration, from what the service already keeps: accounts and their sessions, favorites,
 * PRIM calls per day, the GTFS, the database and the JVM, and checks of the public pages. Anonymous: counts only.
 */
@Service
public class AdminStatsService {

    private static final Logger log = LoggerFactory.getLogger(AdminStatsService.class);

    /** Days of history at most */
    public static final int MAX_DAYS = 366;

    private static final int TOP = 10;

    /** Routes listed at most, the most requested first: about all of them */
    static final int ENDPOINTS = 60;

    /** Sites checked again after this long at most (the page reloads them) */
    private static final Duration SITES_MAX_AGE = Duration.ofMinutes(1);

    private static final Duration SITE_TIMEOUT = Duration.ofSeconds(5);

    /** Wait before a site that didn't answer is asked again, within the same check */
    private static final Duration SITE_RETRY_PAUSE = Duration.ofSeconds(3);

    private final AdminStatsRepository repository;

    private final NetworkRepository networkRepository;

    private final NetworkService networkService;

    private final GtfsImportRepository gtfsImportRepository;

    private final GtfsImportService gtfsImportService;

    private final ApiQuota apiQuota;

    private final ApplicationProperties applicationProperties;

    private final ObjectProvider<BuildProperties> buildProperties;

    private final UsageRecorder usageRecorder;

    private final AppVersion appVersion;

    private final Clock clock;

    private final SecurityEvents securityEvents;

    private final Availability availability;

    private final TaskJournal tasks;

    private final TelemetryRecorder telemetryRecorder;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(SITE_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();

    private volatile Sites sites;

    public AdminStatsService(AdminStatsRepository repository, NetworkRepository networkRepository, NetworkService networkService,
                             GtfsImportRepository gtfsImportRepository, GtfsImportService gtfsImportService, ApiQuota apiQuota,
                             ApplicationProperties applicationProperties, ObjectProvider<BuildProperties> buildProperties,
                             UsageRecorder usageRecorder, AppVersion appVersion, Clock clock, SecurityEvents securityEvents,
                             Availability availability, TaskJournal tasks, TelemetryRecorder telemetryRecorder) {
        this.telemetryRecorder = telemetryRecorder;
        this.availability = availability;
        this.tasks = tasks;
        this.securityEvents = securityEvents;
        this.repository = repository;
        this.networkRepository = networkRepository;
        this.networkService = networkService;
        this.gtfsImportRepository = gtfsImportRepository;
        this.gtfsImportService = gtfsImportService;
        this.apiQuota = apiQuota;
        this.applicationProperties = applicationProperties;
        this.buildProperties = buildProperties;
        this.usageRecorder = usageRecorder;
        this.appVersion = appVersion;
        this.clock = clock;
    }

    /**
     * @param signUps        accounts created per day over the period (days without one left out)
     * @param activePerDay   accounts that used the app per day, last 7 days only (sessions renewed every hour of use)
     * @param lastSignIns    accounts per time since their last sign-in: today, 7d, 30d, 90d, older, never
     * @param favoritesPerAccount accounts per number of favorites: 0, 1, 2-4, 5-9, 10+
     */
    public record Accounts(AccountCounts counts, List<DayCount> signUps, List<DayCount> activePerDay, List<GroupCount> lastSignIns,
                           List<GroupCount> favoritesPerAccount) {
    }

    public record TopStop(String id, String name, int count) {
    }

    public record TopLine(LineSummary line, int count) {
    }

    /**
     * @param perKind HOME, WORK, PLACE, STOP, LINE (positions are never given, only counted)
     * @param created favorites added per day over the period
     */
    public record Favorites(int total, int accounts, List<GroupCount> perKind, List<TopStop> stops, List<TopLine> lines,
                            List<DayCount> created) {
    }

    /** A PRIM API and its daily quota: what PRIM allows, and what this server allows itself (90 %, guests' share) */
    public record ApiLimit(ApiQuota.Api api, int perDay, int limit, int guestLimit) {
    }

    /** @param days calls per day and feature, today's from the live counters */
    public record Quotas(List<ApiLimit> apis, List<QuotaDay> days) {
    }

    /**
     * @param publishedVersion version of the GTFS published by IDFM now (null when unknown)
     * @param importedVersion  version of the GTFS in use
     */
    public record Network(Map<TransportMode, Integer> linesPerMode, int stopAreas, int quays, Calendar calendar,
                          Instant publishedVersion, Instant importedVersion, DatabaseInfo database, List<TableSize> tables) {
    }

    /**
     * @param version     the release running ({@link AppVersion}: the git tag's vX.Y.Z, "dev" otherwise)
     * @param builtAt     when the running jar was built (null without build information, e.g. from the IDE)
     * @param diskFree    free space where the GTFS import builds the new schema ({@link GtfsImportService#disk()})
     * @param diskNeeded  a GTFS import doesn't start with less free
     * @param systemCpu   share of the machine's CPU in use (0-1, null when unknown)
     * @param heapUsed    the server's own memory (JVM heap): what runs out first
     */
    public record SystemInfo(String version, String java, String springBoot, Instant builtAt, Instant startedAt, long uptimeSeconds, int processors,
                             Double systemCpu, Double loadAverage, long heapUsed, long heapMax, Long memoryTotal, Long memoryFree,
                             long diskFree, long diskTotal, long diskNeeded) {
    }

    /**
     * @param status            HTTP status (redirects not followed), null without answer
     * @param certificateExpiry end of validity of the TLS certificate, null over HTTP
     */
    public record SiteCheck(String url, Integer status, Long millis, Instant certificateExpiry, String error) {
    }

    public record Sites(Instant checkedAt, List<SiteCheck> sites) {
    }

    /**
     * @param perHour   requests per hour (UTC) of every route
     * @param endpoints routes, the most requested first
     * @param callers   requests per Paris day and kind of caller
     */
    public record Usage(List<AdminStatsRepository.HourRequests> perHour, List<AdminStatsRepository.EndpointRequests> endpoints,
                        List<AdminStatsRepository.CallerRequests> callers) {
    }

    /**
     * @param metrics      distinct members per day: active:account, active:guest, platform:…, version:…, visitors:<site>
     * @param viewsPerDay  page views per day and site
     * @param pagesReadAt  when the page log of nginx was last read, null if it isn't (development)
     */
    public record Audience(List<AdminStatsRepository.MetricCount> metrics, List<AdminStatsRepository.HostViews> viewsPerDay,
                           List<AdminStatsRepository.PageViews> pages, List<AdminStatsRepository.ReferrerViews> referrers,
                           Instant pagesReadAt) {
    }

    /**
     * Security of the service: refused credentials and access since the start (memory only), who can get in, the last
     * admin actions
     *
     * @param since       when the counts started: the start of the service
     * @param adminEmails addresses that get the admin role (application.admin-emails): more admin accounts than these
     *                    is worth a look
     */
    public record Security(Instant since, List<SecurityEvents.Count> events, AdminStatsRepository.AccessCounts access,
                           int adminEmails, List<SecurityEvents.AdminAction> actions) {
    }

    public Security security() {
        return new Security(Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()), securityEvents.counts(),
            repository.accessCounts(), applicationProperties.getAdminEmails().size(), securityEvents.adminActions());
    }

    public Usage usage(int days) {
        usageRecorder.flush();
        LocalDate from = from(today(), days);
        Instant since = from.atStartOfDay(ParisTime.ZONE).toInstant();
        return new Usage(repository.requestsPerHour(since), repository.endpoints(since, ENDPOINTS), repository.callersPerDay(from));
    }

    public Audience audience(int days) {
        usageRecorder.flush();
        LocalDate from = from(today(), days);
        return new Audience(repository.metricsPerDay(from), repository.viewsPerDay(from), repository.topPages(from, 30),
            repository.topReferrers(from, 20), repository.pagesReadAt());
    }

    public Accounts accounts(int days) {
        LocalDate today = today();
        return new Accounts(repository.accountCounts(today), repository.signUpsPerDay(from(today, days)),
            repository.activeAccountsPerDay(today.minusDays(6)), repository.lastSignIns(today), repository.favoritesPerAccount());
    }

    public Favorites favorites(int days) {
        List<GroupCount> perKind = repository.favoritesPerKind();
        List<FavoriteTarget> topStops = repository.topFavoriteStops(TOP);
        Map<String, NetworkRepository.StopAreaRow> stopAreas = networkRepository.findStopAreas(topStops.stream().map(FavoriteTarget::id).toList());
        List<TopStop> stops = topStops.stream()
            .map(stop -> new TopStop(stop.id(), Optional.ofNullable(stopAreas.get(stop.id())).map(NetworkRepository.StopAreaRow::name).orElse(null),
                stop.count()))
            .toList();
        List<TopLine> lines = repository.topFavoriteLines(TOP).stream()
            .map(line -> new TopLine(networkService.getLine(line.id())
                .orElse(new LineSummary(line.id(), line.id(), null, null, null, null)), line.count()))
            .toList();
        return new Favorites(perKind.stream().mapToInt(GroupCount::count).sum(), repository.accountsWithFavorites(), perKind, stops, lines,
            repository.favoritesPerDay(from(today(), days)));
    }

    public Quotas quotas(int days) {
        Map<ApiQuota.Api, ApiQuota.Usage> usage = new EnumMap<>(ApiQuota.Api.class);
        apiQuota.usage().forEach(api -> usage.put(api.api(), api));
        List<ApiLimit> apis = usage.values().stream()
            .map(api -> new ApiLimit(api.api(), api.api().perDay(), api.limit(), api.guestLimit()))
            .toList();
        LocalDate today = apiQuota.day();
        List<QuotaDay> history = new ArrayList<>(repository.quotaDays(from(today, days)).stream()
            .filter(day -> !day.day().equals(today))
            .toList());
        apiQuota.featureUsage().forEach(feature -> history.add(new QuotaDay(today, feature.feature().name(), feature.api().name(),
            feature.calls(), feature.guestCalls())));
        return new Quotas(apis, history);
    }

    public Network network() {
        Map<TransportMode, Integer> linesPerMode = new EnumMap<>(TransportMode.class);
        networkService.getLines().values().forEach(line -> {
            if (line.mode() != null) {
                linesPerMode.merge(line.mode(), 1, Integer::sum);
            }
        });
        Map<String, Integer> stops = repository.stopCounts();
        Instant imported = gtfsImportRepository.findLastSuccess().map(GtfsImport::feedDate).orElse(null);
        return new Network(linesPerMode, stops.getOrDefault("stopAreas", 0), stops.getOrDefault("quays", 0), repository.calendar(),
            gtfsImportService.publishedVersion().orElse(null), imported, repository.database(), repository.tableSizes());
    }

    public SystemInfo system() {
        var runtime = ManagementFactory.getRuntimeMXBean();
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        Double systemCpu = null;
        Long memoryTotal = null;
        Long memoryFree = null;
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            systemCpu = ratio(os.getCpuLoad());
            memoryTotal = os.getTotalMemorySize();
            memoryFree = os.getFreeMemorySize();
        }
        double load = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
        GtfsImportService.Disk disk = gtfsImportService.disk();
        BuildProperties build = buildProperties.getIfAvailable();
        return new SystemInfo(appVersion.get(), Runtime.version().toString(), SpringBootVersion.getVersion(), build == null ? null : build.getTime(),
            Instant.ofEpochMilli(runtime.getStartTime()), runtime.getUptime() / 1000, Runtime.getRuntime().availableProcessors(),
            systemCpu, load < 0 ? null : load, heap.getUsed(), heap.getMax(), memoryTotal, memoryFree, disk.free(),
            disk.total(), disk.needed());
    }

    /** The monitored pages, checked in parallel at most once a minute */
    public Sites sites() {
        Sites current = sites;
        if (current != null && current.checkedAt().plus(SITES_MAX_AGE).isAfter(clock.instant())) {
            return current;
        }
        return checkAgain(current);
    }

    /** The sites checked now, once for those asking together: whoever comes second gets the check that replaced [current] */
    private Sites checkAgain(Sites current) {
        synchronized (this) {
            if (sites != current) {
                return sites;
            }
            List<String> urls = applicationProperties.getMonitoredSites();
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<SiteCheck>> checks = urls.stream().map(url -> executor.submit(() -> checkTwice(url, this::check, AdminStatsService::pauseBeforeRetry))).toList();
                List<SiteCheck> results = new ArrayList<>();
                for (int i = 0; i < checks.size(); i++) {
                    try {
                        results.add(checks.get(i).get());
                    } catch (Exception e) {
                        results.add(new SiteCheck(urls.get(i), null, null, null, e.getMessage()));
                    }
                }
                results.forEach(check -> availability.record(Availability.SITE + check.url(), up(check),
                    check.millis() == null ? SITE_TIMEOUT.toMillis() : check.millis()));
                sites = new Sites(clock.instant(), results);
            }
            return sites;
        }
    }

    /**
     * The sites checked every minute, whether an admin looks or not: their availability is kept per hour. On a thread of
     * its own ({@code GtfsUpdateWatcher}): a site that doesn't answer lasts 13 s. The last check, dated of its end, is not
     * a minute old yet: it is made whatever its age.
     */
    @Scheduled(initialDelay = 30, fixedRate = 60, timeUnit = TimeUnit.SECONDS)
    public void checkSites() {
        tasks.run("sites-check", () -> checkAgain(sites));
    }

    /** A site answered without a server error (a redirect or a 404 is an answer) */
    static boolean up(SiteCheck check) {
        return check.status() != null && check.status() < 500;
    }

    /**
     * @param hours per hour and target ({@code site:<url>}, {@code prim:<API>}) over the period
     */
    public record AvailabilityHistory(List<Availability.HourCount> hours) {
    }

    /** @param metrics per day: {@code feature:…}, {@code error:<version>:<type>@<place>}, {@code timing:<measure>:<bucket>} */
    public record Telemetry(List<TelemetryRecorder.DayMetric> metrics) {
    }

    public Telemetry telemetry(int days) {
        return new Telemetry(telemetryRecorder.since(from(today(), days)));
    }

    public AvailabilityHistory availability(int days) {
        return new AvailabilityHistory(availability.since(clock.instant().minus(Duration.ofDays(Math.clamp(days, 1, 90)))));
    }

    /**
     * [url] checked, and once more after a pause when it didn't answer at all (no status: timeout, connection refused or
     * reset, TLS): a blip of a few seconds is no site down. An answer, even a 5xx, is kept as it is. Each try without an
     * answer is logged with its error, the only trace of why.
     */
    static SiteCheck checkTwice(String url, Function<String, SiteCheck> check, Runnable pause) {
        SiteCheck first = check.apply(url);
        if (first.status() != null) {
            return first;
        }
        log.info("Site {} didn't answer ({}), asked again", url, first.error());
        pause.run();
        SiteCheck second = check.apply(url);
        if (second.status() == null) {
            log.warn("Site {} didn't answer twice: {}", url, second.error());
        }
        return second;
    }

    private static void pauseBeforeRetry() {
        try {
            Thread.sleep(SITE_RETRY_PAUSE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private SiteCheck check(String url) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(SITE_TIMEOUT).GET().build();
        long start = System.nanoTime();
        try {
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            long millis = Duration.ofNanos(System.nanoTime() - start).toMillis();
            Instant expiry = response.sslSession().map(AdminStatsService::certificateExpiry).orElse(null);
            return new SiteCheck(url, response.statusCode(), millis, expiry, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new SiteCheck(url, null, null, null, "interrupted");
        } catch (Exception e) {
            return new SiteCheck(url, null, null, null, e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        }
    }

    private static Instant certificateExpiry(SSLSession session) {
        try {
            return session.getPeerCertificates()[0] instanceof X509Certificate certificate ? certificate.getNotAfter().toInstant() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static Double ratio(double value) {
        return value < 0 || Double.isNaN(value) ? null : value;
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(ParisTime.ZONE));
    }

    /** The first day of a period of [days] days ending today */
    private static LocalDate from(LocalDate today, int days) {
        return today.minusDays(Math.clamp(days, 1, MAX_DAYS) - 1L);
    }
}
