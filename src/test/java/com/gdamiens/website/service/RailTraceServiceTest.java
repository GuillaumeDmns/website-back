package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.repository.RailTraceRepository.GapRow;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RailTraceServiceTest {

    private static final Map<String, LineSummary> LINES = Map.of(
        "C01729", new LineSummary("C01729", "E", "RER E", TransportMode.RER, "B94E9A", "FFFFFF"),
        "C01740", new LineSummary("C01740", "L", "L", TransportMode.TRANSILIEN, "D282BE", "FFFFFF"),
        "C01742", new LineSummary("C01742", "A", "RER A", TransportMode.RER, "FF1400", "FFFFFF"),
        "C02368", new LineSummary("C02368", "TER", "TER Bourgogne", TransportMode.TER, "AAAAAA", "000000"));

    @Test
    void tellsEachLineDrawnWithoutAPartOfItsWayOnce() {
        List<RailTraceService.Gap> gaps = RailTraceService.toGaps(List.of(
            // The farthest first, as the repository gives them
            new GapRow("IDFM:C01740", "Bécon les Bruyères", 900.4),
            new GapRow("IDFM:C01740", "Courbevoie", 450.0),
            new GapRow("IDFM:C01729", "Vaires - Torcy", 4180.0),
            // Twice in the GTFS (two quays): once
            new GapRow("IDFM:C01729", "Vaires - Torcy", 4170.0),
            // Not in the traces at all
            new GapRow("IDFM:C01742", "Châtelet", null),
            new GapRow("IDFM:C01742", "Nation", null),
            // The maps leave the TER out, and a line unknown to the GTFS
            new GapRow("IDFM:C02368", "Montargis", null),
            new GapRow("IDFM:C09999", "Ailleurs", 500.0)), LINES);

        assertThat(gaps).extracting(gap -> gap.line().name()).containsExactly("A", "E", "L");
        assertThat(gaps.get(0).meters()).isNull();
        assertThat(gaps.get(1).stops()).containsExactly("Vaires - Torcy");
        assertThat(gaps.get(1).meters()).isEqualTo(4180);
        assertThat(gaps.get(2).stops()).containsExactly("Bécon les Bruyères", "Courbevoie");
        assertThat(gaps.get(2).meters()).isEqualTo(900);
    }
}
