package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.StopAreaSummary;
import com.gdamiens.website.controller.object.v2.TimetableEntry;
import com.gdamiens.website.repository.NetworkRepository;
import com.gdamiens.website.repository.NetworkRepository.TimetableRow;
import com.gdamiens.website.utils.ParisTime;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TimetableServiceTest {

    @Test
    void neitherLosesNorRepeatsTheDeparturesOfALineRunningAllNight() {
        NetworkService networkService = mock(NetworkService.class);
        NetworkRepository repository = mock(NetworkRepository.class);
        when(networkService.getStopAreaSummary("IDFM:71264")).thenReturn(Optional.of(mock(StopAreaSummary.class)));
        when(networkService.getLine("C01371")).thenReturn(Optional.of(mock(LineSummary.class)));
        // Every half hour, on each day's calendar
        List<TimetableRow> rows = IntStream.range(0, 48).mapToObj(i -> new TimetableRow((short) 0, i * 1800, null, "IDFM:71517", "La Défense")).toList();
        when(repository.findTimetable(eq("IDFM:71264"), eq("IDFM:C01371"), any())).thenReturn(rows);
        TimetableService service = new TimetableService(networkService, repository);
        LocalDate date = LocalDate.of(2026, 12, 31);

        for (LocalDate day : List.of(date, date.plusDays(1))) {
            List<Instant> times = service.getServiceDayTimetable("IDFM:71264", "C01371", day).orElseThrow()
                .directions().getFirst().departures().stream().map(TimetableEntry::time).toList();

            assertThat(times).hasSize(48).startsWith(ParisTime.ofServiceDay(day, 3 * 3600))
                .endsWith(ParisTime.ofServiceDay(day.plusDays(1), 2 * 3600 + 1800));
        }
    }
}
