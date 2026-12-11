package com.gdamiens.website.supervision;

import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.service.RailTraceService.Gap;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AlertsRailTracesTest {

    private static final LineSummary RER_E = new LineSummary("C01729", "E", "RER E", TransportMode.RER, "B94E9A", "FFFFFF");

    private static final LineSummary L = new LineSummary("C01740", "L", "L", TransportMode.TRANSILIEN, "D282BE", "FFFFFF");

    @Test
    void saysHowFarTheLinesStopIsFromItsTraces() {
        assertThat(Alerts.railTraceText(new Gap(RER_E, List.of("Vaires - Torcy"), 4180)))
            .isEqualTo("Tracés IDFM : le RER E passe à 4,2 km de Vaires - Torcy, que la carte ne relie pas");
        assertThat(Alerts.railTraceText(new Gap(L, List.of("Bécon les Bruyères", "Courbevoie"), 450)))
            .isEqualTo("Tracés IDFM : la ligne L passe à 450 m de Bécon les Bruyères (et 1 autre arrêt), que la carte ne relie pas");
        assertThat(Alerts.railTraceText(new Gap(L, List.of("Bécon les Bruyères", "Courbevoie", "La Défense"), 450)))
            .endsWith("(et 2 autres arrêts), que la carte ne relie pas");
    }

    @Test
    void saysALineMissingFromTheTraces() {
        assertThat(Alerts.railTraceText(new Gap(RER_E, List.of("Haussmann - Saint-Lazare"), null)))
            .isEqualTo("Tracés IDFM : le RER E n'y est pas, la carte le dessine d'après le GTFS");
        assertThat(Alerts.railTraceText(new Gap(L, List.of("Gare Saint-Lazare"), null)))
            .isEqualTo("Tracés IDFM : la ligne L n'y est pas, la carte la dessine d'après le GTFS");
    }
}
