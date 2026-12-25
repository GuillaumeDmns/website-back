package com.gdamiens.website.supervision;

import com.gdamiens.website.configuration.ApplicationProperties;
import com.gdamiens.website.repository.GtfsImportRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The checks are scheduled whether the one before is over or not */
class AlertsScheduledCheckTest {

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aCheckLongerThanAMinuteLeavesTheNextOneOut() throws InterruptedException {
        GtfsImportRepository imports = mock(GtfsImportRepository.class);
        CountDownLatch end = new CountDownLatch(1);
        when(imports.findLastSuccess()).thenAnswer(call -> {
            end.await();
            return Optional.empty();
        });
        TaskJournal tasks = new TaskJournal(Clock.systemUTC());
        Alerts alerts = new Alerts(imports, null, null, null, null, null, tasks, null, new ApplicationProperties(), Clock.systemUTC(), null,
            null, null);
        Thread slow = Thread.ofVirtual().start(() -> {
            try {
                alerts.scheduledCheck();
            } catch (RuntimeException e) {
                // The rest of the check, without its services
            }
        });
        verify(imports, timeout(2_000)).findLastSuccess();

        // Neither waited for (two checks in a row would be seconds apart) nor counted
        alerts.scheduledCheck();

        verify(imports, times(1)).findLastSuccess();
        assertThat(tasks.tasks()).singleElement().satisfies(task -> {
            assertThat(task.running()).isTrue();
            assertThat(task.runs()).isZero();
        });
        end.countDown();
        slow.join();
    }
}
