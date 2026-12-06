package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.LineBranch;
import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.LineDirection;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.StopRef;
import com.gdamiens.website.model.TransportMode;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DestinationNamesTest {

    private static LineDetail line(String... stops) {
        return new LineDetail(new LineSummary("C1", "1", null, TransportMode.METRO, null, null), List.of(new LineDirection(0, List.of(
            new LineBranch(stops[stops.length - 1], 10, Arrays.stream(stops).map(name -> new StopRef(name, name, 48.8, 2.3)).toList(), List.of())))));
    }

    @Test
    void namesADestinationAsTheLinesStopArea() {
        Map<String, String> l = DestinationNames.of(line("Gare Saint-Lazare", "Bécon les Bruyères", "Versailles Rive Droite"));
        Map<String, String> metro1 = DestinationNames.of(line("La Défense", "Esplanade de la Défense", "Château de Vincennes"));
        Map<String, String> metro3 = DestinationNames.of(line("Pont de Levallois - Bécon", "Gallieni"));

        // The board's names (real time) as the sheet's (GTFS)
        assertThat(DestinationNames.named("Paris Saint-Lazare", l)).isEqualTo("Gare Saint-Lazare");
        assertThat(DestinationNames.named("La Défense (Grande Arche)", metro1)).isEqualTo("La Défense");
        assertThat(DestinationNames.named("Gallieni (Parc de Bagnolet)", metro3)).isEqualTo("Gallieni");
        assertThat(DestinationNames.named("Versailles Rive Droite", l)).isEqualTo("Versailles Rive Droite");
        // Unknown to the line: as it is
        assertThat(DestinationNames.named("Nanterre Université", l)).isEqualTo("Nanterre Université");
        assertThat(DestinationNames.named(null, l)).isNull();
        // "Esplanade de la Défense" has a word more than "La Défense": never taken for it
        assertThat(DestinationNames.named("Défense", metro1)).isEqualTo("La Défense");
    }

    @Test
    void leavesAsTheyAreTheNamesTwoStopsWouldShare() {
        Map<String, String> names = DestinationNames.of(line("Mairie", "Gare", "Mairie (Annexe)"));

        assertThat(DestinationNames.named("Mairie", names)).isEqualTo("Mairie");
        assertThat(DestinationNames.named("La Mairie", names)).isEqualTo("La Mairie");
    }
}
