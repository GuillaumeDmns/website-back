package com.gdamiens.website.supervision;

import com.gdamiens.website.client.ApiQuota;
import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.repository.AdminStatsRepository;
import com.gdamiens.website.service.AdminStatsService;
import com.gdamiens.website.usage.TelemetryRecorder;
import com.gdamiens.website.utils.ParisTime;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The day before in a few lines, pushed to the phone every morning (quietly) with the alerts' ntfy topic: users, PRIM calls,
 * errors of the server and of the apps, alerts. Counts only, like the administration.
 */
@Component
public class DailySummary {

    /** What the summary says, from the figures of [day] and the last 24 h */
    public record Figures(LocalDate day, int accounts, int guests, int visitors, Map<ApiQuota.Api, Integer> primCalls, int serverErrors,
                          int serverWarnings, long appErrors, int alertsRaised, int alertsNow) {
    }

    private static final Map<ApiQuota.Api, String> SHORT = Map.of(
        ApiQuota.Api.STOP_MONITORING, "passages",
        ApiQuota.Api.ESTIMATED_TIMETABLE, "véhicules",
        ApiQuota.Api.NAVITIA, "Navitia",
        ApiQuota.Api.DISRUPTIONS_BULK, "trafic");

    private final AdminStatsService adminStatsService;

    private final LogJournal logJournal;

    private final TelemetryRecorder telemetry;

    private final Alerts alerts;

    private final TaskJournal taskJournal;

    private final ApplicationProperties.Alerts settings;

    private final Clock clock;

    public DailySummary(AdminStatsService adminStatsService, LogJournal logJournal, TelemetryRecorder telemetry, Alerts alerts,
                        TaskJournal taskJournal, ApplicationProperties properties, Clock clock) {
        this.adminStatsService = adminStatsService;
        this.logJournal = logJournal;
        this.telemetry = telemetry;
        this.alerts = alerts;
        this.taskJournal = taskJournal;
        this.settings = properties.getAlerts();
        this.clock = clock;
    }

    @Scheduled(cron = "0 0 8 * * *", zone = "Europe/Paris")
    public void scheduledSend() {
        if (settings.isDailySummary()) {
            taskJournal.run("daily-summary", this::send);
        }
    }

    /**
     * Pushes the summary now
     *
     * @return its text, and whether ntfy took it
     */
    public Sent send() {
        String text = text(figures());
        return new Sent(text, alerts.push("Résumé d'hier", text, "low", "bar_chart"));
    }

    public record Sent(String text, boolean pushed) {
    }

    Figures figures() {
        Instant now = clock.instant();
        LocalDate yesterday = LocalDate.ofInstant(now, ParisTime.ZONE).minusDays(1);
        int accounts = 0;
        int guests = 0;
        int visitors = 0;
        for (AdminStatsRepository.MetricCount metric : adminStatsService.audience(2).metrics()) {
            if (!metric.day().equals(yesterday)) {
                continue;
            }
            if ("active:account".equals(metric.metric())) {
                accounts += metric.count();
            } else if ("active:guest".equals(metric.metric())) {
                guests += metric.count();
            } else if (metric.metric().startsWith("visitors:")) {
                visitors += metric.count();
            }
        }
        Map<ApiQuota.Api, Integer> prim = new EnumMap<>(ApiQuota.Api.class);
        for (AdminStatsRepository.QuotaDay day : adminStatsService.quotas(2).days()) {
            if (day.day().equals(yesterday)) {
                prim.merge(ApiQuota.Api.valueOf(day.api()), day.calls(), Integer::sum);
            }
        }
        Instant dayAgo = now.minus(Duration.ofHours(24));
        int errors = 0;
        int warnings = 0;
        for (LogJournal.Hour hour : logJournal.logs().perHour()) {
            if (!hour.hour().isBefore(dayAgo)) {
                errors += hour.errors();
                warnings += hour.warnings();
            }
        }
        long appErrors = telemetry.errorsOn(yesterday).values().stream().mapToLong(Long::longValue).sum();
        Alerts.State state = alerts.state();
        int raised = (int) state.history().stream().filter(event -> !event.resolved() && event.at().isAfter(dayAgo)).count();
        return new Figures(yesterday, accounts, guests, visitors, prim, errors, warnings, appErrors, raised, state.raised().size());
    }

    static String text(Figures figures) {
        List<String> lines = new ArrayList<>();
        lines.add("Utilisateurs : " + number(figures.accounts()) + " compte" + plural(figures.accounts()) + ", " + number(figures.guests())
            + " appareil" + plural(figures.guests()) + " invité" + plural(figures.guests()) + ", " + number(figures.visitors()) + " visiteur"
            + plural(figures.visitors()) + " des sites");
        int total = figures.primCalls().values().stream().mapToInt(Integer::intValue).sum();
        List<String> apis = new ArrayList<>();
        figures.primCalls().forEach((api, calls) -> {
            if (calls > 0) {
                apis.add(SHORT.getOrDefault(api, api.name()) + " " + number(calls));
            }
        });
        lines.add("PRIM : " + number(total) + " appel" + plural(total) + (apis.isEmpty() ? "" : " (" + String.join(", ", apis) + ")"));
        lines.add("Serveur : " + number(figures.serverErrors()) + " erreur" + plural(figures.serverErrors()) + ", "
            + number(figures.serverWarnings()) + " avertissement" + plural(figures.serverWarnings()) + " en 24 h");
        lines.add("App : " + number(figures.appErrors()) + " erreur" + plural(figures.appErrors()) + " (tous appareils)");
        lines.add("Alertes : " + figures.alertsRaised() + " levée" + plural(figures.alertsRaised()) + " en 24 h, "
            + (figures.alertsNow() == 0 ? "aucune en cours" : figures.alertsNow() + " en cours"));
        return String.join("\n", lines);
    }

    private static String plural(long count) {
        return count > 1 ? "s" : "";
    }

    /** French grouping: 12 345 (narrow no-break space) */
    private static String number(long count) {
        return String.format(Locale.FRANCE, "%,d", count).replace(' ', ' ').replace(' ', ' ');
    }
}
