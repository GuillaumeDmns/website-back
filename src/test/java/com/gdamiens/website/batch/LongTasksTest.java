package com.gdamiens.website.batch;

import com.gdamiens.website.client.ApiQuotaStore;
import com.gdamiens.website.configuration.SchedulerConfig;
import com.gdamiens.website.repository.GtfsImportRepository;
import com.gdamiens.website.service.AdminStatsService;
import com.gdamiens.website.service.GtfsImportService;
import com.gdamiens.website.service.NetworkVehicleFeed;
import com.gdamiens.website.service.RailTraceService;
import com.gdamiens.website.supervision.Alerts;
import com.gdamiens.website.supervision.TaskJournal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The tasks that last (an import, a slow PRIM answer, a site or ntfy not answering) hold up no other one: with virtual threads, Spring runs every
 * {@code fixedDelay} task on a single thread, and each run of the others on a thread of its own
 */
class LongTasksTest {

    private static final long SOON = 2_000;

    private final GtfsImportService gtfsImportService = mock(GtfsImportService.class);

    private final RailTraceService railTraceService = mock(RailTraceService.class);

    private final NetworkVehicleFeed networkVehicleFeed = mock(NetworkVehicleFeed.class);

    private final Alerts alerts = mock(Alerts.class);

    private final AdminStatsService adminStatsService = mock(AdminStatsService.class);

    /** One of the tasks on the single thread */
    private final ApiQuotaStore quotaStore = mock(ApiQuotaStore.class);

    private final CountDownLatch end = new CountDownLatch(1);

    /** Lasts until the end of the test */
    private final Answer<Void> endless = call -> {
        end.await();
        return null;
    };

    @AfterEach
    void endTheLongTasks() {
        end.countDown();
    }

    @Test
    void theApplicationHasSuchAScheduler() {
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
            .withUserConfiguration(SchedulerConfig.class)
            .withPropertyValues("spring.threads.virtual.enabled=true")
            .run(context -> assertThat(context.getBean(TaskScheduler.class)).isInstanceOf(SimpleAsyncTaskScheduler.class));
    }

    @Test
    void theOtherTasksGoOnDuringTheImports() {
        when(gtfsImportService.publishedVersion()).thenReturn(Optional.of(Instant.parse("2026-12-24T07:00:00Z")));
        doAnswer(endless).when(gtfsImportService).importGtfs(any(), any());
        doAnswer(endless).when(railTraceService).importNewVersion();

        try (AnnotationConfigApplicationContext application = scheduled()) {
            verify(gtfsImportService, timeout(SOON)).importGtfs(any(), any());
            verify(railTraceService, timeout(SOON).atLeastOnce()).importNewVersion();

            clearInvocations(networkVehicleFeed, alerts, quotaStore);
            verify(networkVehicleFeed, timeout(SOON).atLeast(3)).tick();
            verify(alerts, timeout(SOON).atLeast(3)).scheduledCheck();
            verify(quotaStore, timeout(SOON).atLeast(3)).save();
            // Its next checks come during the import: they don't start another one
            verify(gtfsImportService, after(200).times(1)).publishedVersion();
            end.countDown();
        }
    }

    @Test
    void theOtherTasksGoOnWhileTheNetworkIsRead() {
        doAnswer(endless).when(networkVehicleFeed).tick();

        try (AnnotationConfigApplicationContext application = scheduled()) {
            verify(networkVehicleFeed, timeout(SOON).atLeastOnce()).tick();

            clearInvocations(alerts, quotaStore);
            verify(alerts, timeout(SOON).atLeast(3)).scheduledCheck();
            verify(quotaStore, timeout(SOON).atLeast(3)).save();
            end.countDown();
        }
    }

    @Test
    void theOtherTasksGoOnWhileASiteDoesNotAnswer() {
        doAnswer(endless).when(adminStatsService).checkSites();

        try (AnnotationConfigApplicationContext application = scheduled()) {
            verify(adminStatsService, timeout(SOON).atLeastOnce()).checkSites();

            clearInvocations(alerts, quotaStore);
            verify(alerts, timeout(SOON).atLeast(3)).scheduledCheck();
            verify(quotaStore, timeout(SOON).atLeast(3)).save();
            end.countDown();
        }
    }

    @Test
    void theOtherTasksGoOnWhileNtfyDoesNotAnswer() {
        doAnswer(endless).when(alerts).scheduledCheck();

        try (AnnotationConfigApplicationContext application = scheduled()) {
            verify(alerts, timeout(SOON).atLeastOnce()).scheduledCheck();

            clearInvocations(adminStatsService, quotaStore);
            verify(adminStatsService, timeout(SOON).atLeast(3)).checkSites();
            verify(quotaStore, timeout(SOON).atLeast(3)).save();
            end.countDown();
        }
    }

    /** The tasks on a scheduler like the application's, without their first delays and with short periods */
    private AnnotationConfigApplicationContext scheduled() {
        AnnotationConfigApplicationContext application = new AnnotationConfigApplicationContext();
        application.register(SchedulerConfig.class);
        application.registerBean("taskScheduler", TaskScheduler.class, HurriedScheduler::new);
        application.registerBean(GtfsUpdateWatcher.class,
            () -> new GtfsUpdateWatcher(gtfsImportService, mock(GtfsImportRepository.class), new TaskJournal(Clock.systemUTC())));
        application.registerBean(RailTraceWatcher.class, () -> new RailTraceWatcher(railTraceService));
        application.registerBean(NetworkVehicleFeed.class, () -> networkVehicleFeed);
        application.registerBean(Alerts.class, () -> alerts);
        application.registerBean(AdminStatsService.class, () -> adminStatsService);
        application.registerBean(ApiQuotaStore.class, () -> quotaStore);
        application.refresh();
        return application;
    }

    private static final class HurriedScheduler extends SimpleAsyncTaskScheduler {

        private static final Duration PERIOD = Duration.ofMillis(20);

        private HurriedScheduler() {
            setVirtualThreads(true);
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, Duration delay) {
            return super.scheduleWithFixedDelay(task, PERIOD);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, Duration period) {
            return super.scheduleAtFixedRate(task, PERIOD);
        }
    }
}
