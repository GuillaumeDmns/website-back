package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.JourneyPoint;
import com.gdamiens.website.controller.object.v2.JourneySection;
import com.gdamiens.website.controller.object.v2.JourneyStop;
import com.gdamiens.website.exceptions.CustomException;
import com.gdamiens.website.model.TransportMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JourneyServiceTest {

    @Test
    void turnsPlacesIntoNavitiaOnes() {
        assertThat(JourneyService.toNavitiaPlace("48.8443,2.3730")).isEqualTo("2.3730;48.8443");
        assertThat(JourneyService.toNavitiaPlace(" -48.5,-2 ")).isEqualTo("-2;-48.5");
        assertThat(JourneyService.toNavitiaPlace("IDFM:71264")).isEqualTo("stop_area:IDFM:71264");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "Châtelet", "IDFM:monomodalStopPlace:1", "48.8;2.3", "stop_area:IDFM:71264"})
    void refusesOtherPlaces(String place) {
        assertThatThrownBy(() -> JourneyService.toNavitiaPlace(place)).isInstanceOf(CustomException.class);
    }

    @Test
    void forbidsThePhysicalModesOfTheModesLeftOut() {
        assertThat(JourneyService.forbiddenModes(List.of())).isEmpty();
        assertThat(JourneyService.forbiddenModes(null)).isEmpty();

        assertThat(JourneyService.forbiddenModes(List.of(TransportMode.METRO, TransportMode.RER)))
            .contains("physical_mode:Bus", "physical_mode:Tramway", "physical_mode:LocalTrain", "physical_mode:Train")
            .doesNotContain("physical_mode:Metro", "physical_mode:RapidTransit");
    }

    @Test
    void closeSearchesShareTheirAnswer() {
        JourneyService.JourneyQuery here = new JourneyService.JourneyQuery("48.85843,2.34702", "IDFM:70002",
            java.time.Instant.parse("2026-10-10T08:30:42Z"), false, List.of(TransportMode.RER, TransportMode.METRO), false, null, null, false);
        JourneyService.JourneyQuery nextDoor = new JourneyService.JourneyQuery("48.85851,2.34711", " IDFM:70002 ",
            java.time.Instant.parse("2026-10-10T08:30:05Z"), false, List.of(TransportMode.METRO, TransportMode.RER), false, null, null, false);

        assertThat(JourneyService.withSharedPlaces(here)).isEqualTo(JourneyService.withSharedPlaces(nextDoor));
        assertThat(JourneyService.withSharedPlaces(here).from()).isEqualTo("48.8585,2.3470");
        assertThat(JourneyService.withSharedPlaces(here).datetime()).isEqualTo(java.time.Instant.parse("2026-10-10T08:30:00Z"));

        JourneyService.JourneyQuery farther = new JourneyService.JourneyQuery("48.8600,2.3470", "IDFM:70002",
            java.time.Instant.parse("2026-10-10T08:30:00Z"), false, List.of(), false, null, null, false);
        assertThat(JourneyService.withSharedPlaces(farther)).isNotEqualTo(JourneyService.withSharedPlaces(here));
    }

    @Test
    void keepsBusesWhenOnlyNightBusesAreAllowed() {
        // Noctilien and day buses share the Bus physical mode
        assertThat(JourneyService.forbiddenModes(List.of(TransportMode.NOCTILIEN))).doesNotContain("physical_mode:Bus");
    }

    @Test
    void tellsAPathMadeOfItsStopsOnly() {
        // RER A La Défense → Sartrouville as Navitia gives it: Houilles and Sartrouville twice, a few metres apart
        List<double[]> stopsOnly = List.of(new double[]{2.238419, 48.89223}, new double[]{2.222986, 48.895887},
            new double[]{2.185176, 48.920348}, new double[]{2.185185, 48.920204}, new double[]{2.15722, 48.937695},
            new double[]{2.157147, 48.937591});
        assertThat(JourneyService.onlyStops(rerARide(stopsOnly))).isTrue();
        assertThat(JourneyService.onlyStops(rerARide(List.of()))).isTrue();

        // A real path has points between the stops
        List<double[]> path = new java.util.ArrayList<>(stopsOnly);
        path.add(2, new double[]{2.2003, 48.9107});
        assertThat(JourneyService.onlyStops(rerARide(path))).isFalse();
    }

    private static JourneySection rerARide(List<double[]> shape) {
        List<JourneyStop> stops = List.of(new JourneyStop("La Défense", 48.89223, 2.238419, null),
            new JourneyStop("Nanterre - Préfecture", 48.895887, 2.222986, null),
            new JourneyStop("Houilles - Carrières-sur-Seine", 48.920204, 2.185185, null),
            new JourneyStop("Sartrouville", 48.937591, 2.157147, null));
        return new JourneySection(JourneySection.Kind.TRANSIT, null, null, 603,
            new JourneyPoint("La Défense", 48.89223, 2.238419, "IDFM:71517"),
            new JourneyPoint("Sartrouville", 48.937591, 2.157147, "IDFM:64918"),
            null, null, List.of(), stops, List.of(), null, null, null, shape, List.of());
    }
}
