package com.gdamiens.website.service;

import com.gdamiens.website.client.GeoplateformeClient;
import com.gdamiens.website.client.NavitiaClient;
import com.gdamiens.website.client.PhotonClient;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.PlaceResult;
import com.gdamiens.website.controller.object.v2.SearchResult;
import com.gdamiens.website.exceptions.QuotaExceededException;
import com.gdamiens.website.support.Fixtures;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.repository.NetworkRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SearchServiceTest {

    private static final PlaceResult CHATELET = new PlaceResult(PlaceResult.Type.STOP_AREA, "IDFM:71264", "Châtelet (Paris 1er)", 48.8584, 2.347, List.of());

    private final StopSearch stopSearch = mock(StopSearch.class);

    private final GeoplateformeClient geoplateformeClient = mock(GeoplateformeClient.class);

    private final PhotonClient photonClient = mock(PhotonClient.class);

    private final NavitiaClient navitiaClient = mock(NavitiaClient.class);

    private SearchService searchService;

    @BeforeEach
    void setUp() {
        NetworkService networkService = mock(NetworkService.class);
        Map<String, LineSummary> lines = Stream.of(
                new LineSummary("C01383", "13", null, TransportMode.METRO, null, null),
                new LineSummary("C01742", "A", null, TransportMode.RER, null, null),
                new LineSummary("C01743", "B", null, TransportMode.RER, null, null),
                new LineSummary("C01384", "7bis", null, TransportMode.METRO, null, null),
                new LineSummary("C02013", "13", null, TransportMode.BUS, null, null),
                new LineSummary("C01396", "M", null, TransportMode.BUS, null, null),
                new LineSummary("C01405", "N13", null, TransportMode.NOCTILIEN, null, null),
                new LineSummary("C01999", "T3a", null, TransportMode.TRAM, null, null))
            .collect(Collectors.toMap(LineSummary::id, Function.identity()));
        when(networkService.getLines()).thenReturn(lines);
        when(stopSearch.search(anyString(), any(), any(), anyInt())).thenReturn(List.of());
        searchService = new SearchService(networkService, mock(NetworkRepository.class), stopSearch, geoplateformeClient, photonClient, navitiaClient);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "13         | C01383,C02013",
        "metro 13   | C01383",
        "m13        | C01383",
        "bus 13     | C02013",
        "rer b      | C01743",
        "b          | C01743",
        "7bis       | C01384",
        "m          | C01396",
        "noctilien 13 | ",
        "n13        | C01405",
        "t3a        | C01999",
        "tram t3a   | C01999",
        "chatelet   | ",
    })
    void findsLinesByNameAndMode(String query, String ids) {
        assertThat(searchService.searchLines(SearchService.normalize(query)))
            .extracting(LineSummary::id)
            .containsExactly(ids == null ? new String[0] : ids.split(","));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Métro 13    | metro 13",
        "  RER   B   | rer b",
        "Châtelet-Les Halles | chatelet-les halles",
        "L'Haÿ-les-Roses | l'hay-les-roses",
        "gare/lyon!  | gare lyon",
    })
    void normalizesQueries(String query, String normalized) {
        assertThat(SearchService.normalize(query)).isEqualTo(normalized);
    }

    @Test
    void readsTheAddressesAndPlacesOfIleDeFrance() {
        List<PlaceResult> places = SearchService.toGeoPlaces(Fixtures.json("geoplateforme/search.json"));

        // Not Lyon nor the Oise (next to Île-de-France), not the station (the GTFS has it), the town once
        assertThat(places).extracting(PlaceResult::name)
            .containsExactly("8 Rue de Rivoli 75004 Paris", "Tour Eiffel (Paris 7e)", "Orly", "Aéroport de Paris-Orly");
        assertThat(places.getFirst()).isEqualTo(new PlaceResult(PlaceResult.Type.ADDRESS, "address:75104_8249_00008", "8 Rue de Rivoli 75004 Paris",
            48.855372, 2.360909, null));
        assertThat(places.get(1).type()).isEqualTo(PlaceResult.Type.POI);
        assertThat(places.get(1).id()).isEqualTo("poi:SURFACTI0000000000142427");
    }

    @Test
    void searchesStopsAndAddressesWithoutNavitia() {
        // The stops get the exact position, the Géoplateforme the area (about 1 km)
        when(stopSearch.search("chatelet", 48.8512, 2.3456, 10)).thenReturn(List.of(CHATELET));
        when(geoplateformeClient.search("chatelet", 48.85, 2.35, 15)).thenReturn(Fixtures.json("geoplateforme/search.json"));

        SearchResult result = searchService.search("Châtelet", 10, 48.8512, 2.3456);

        assertThat(result.places()).extracting(PlaceResult::type)
            .containsExactly(PlaceResult.Type.STOP_AREA, PlaceResult.Type.ADDRESS, PlaceResult.Type.POI, PlaceResult.Type.ADDRESS, PlaceResult.Type.POI);
        verify(navitiaClient, never()).getPlaces(anyString(), any(), any());
    }

    @Test
    void asksNavitiaWhenTheGeoplateformeFails() {
        when(stopSearch.search(anyString(), any(), any(), anyInt())).thenReturn(List.of(CHATELET));
        when(geoplateformeClient.search(anyString(), any(), any(), anyInt())).thenThrow(new IllegalStateException("503"));
        when(navitiaClient.getPlaces(anyString(), any(), any())).thenReturn(Fixtures.json("navitia/places.json"));

        SearchResult result = searchService.search("rivoli", 10, null, null);

        // Its stop areas are not needed: the GTFS found some
        verify(navitiaClient).getPlaces("rivoli", List.of("address", "poi"), 10);
        assertThat(result.places()).extracting(PlaceResult::name).contains("Châtelet (Paris 1er)", "10 Rue de Rivoli (Paris)");
    }

    /** Neither a refusal nor an answer: the search waits 1.5 s, not for the two in turn, and uses the late answer next */
    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aSilentGeoplateformeHoldsUpNothing() {
        CountDownLatch answers = new CountDownLatch(1);
        when(stopSearch.search(anyString(), any(), any(), anyInt())).thenReturn(List.of(CHATELET));
        when(geoplateformeClient.search(anyString(), any(), any(), anyInt())).thenAnswer(call -> {
            answers.await();
            return Fixtures.json("geoplateforme/search.json");
        });
        when(photonClient.search(anyString(), any(), any(), anyInt())).thenAnswer(call -> {
            answers.await();
            return Fixtures.json("photon/search.json");
        });

        long start = System.nanoTime();
        SearchResult result = searchService.search("m13", 10, null, null);

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(2500));
        assertThat(result.lines()).extracting(LineSummary::id).containsExactly("C01383");
        assertThat(result.places()).containsExactly(CHATELET);

        answers.countDown();
        assertThat(searchService.search("m13", 10, null, null).places()).extracting(PlaceResult::type)
            .contains(PlaceResult.Type.ADDRESS, PlaceResult.Type.POI);
        verify(geoplateformeClient, times(1)).search(anyString(), any(), any(), anyInt());
        verify(photonClient, times(1)).search(anyString(), any(), any(), anyInt());
        verifyNoInteractions(navitiaClient);
    }

    /** It works: the journeys' quota isn't spent on what it is about to give */
    @Test
    void aLateGeoplateformeIsNoReasonToAskNavitia() {
        when(geoplateformeClient.search(anyString(), any(), any(), anyInt())).thenAnswer(call -> {
            Thread.sleep(2000);
            return Fixtures.json("geoplateforme/search.json");
        });
        when(photonClient.search(eq("rivoli"), any(), any(), anyInt())).thenReturn(Fixtures.json("photon/search.json"));
        when(stopSearch.search(eq("chatelet"), any(), any(), anyInt())).thenReturn(List.of(CHATELET));

        // A place of Photon's, then a stop, found meanwhile
        for (String text : List.of("rivoli", "chatelet")) {
            assertThat(searchService.search(text, 10, null, null).places()).isNotEmpty().extracting(PlaceResult::type)
                .doesNotContain(PlaceResult.Type.ADDRESS);
            assertThat(searchService.search(text, 10, null, null).places()).extracting(PlaceResult::type).contains(PlaceResult.Type.ADDRESS);
        }

        verify(geoplateformeClient, times(2)).search(anyString(), any(), any(), anyInt());
        verifyNoInteractions(navitiaClient);
    }

    @Test
    void asksNavitiaWhenNothingElseIsFoundBeforeALateGeoplateforme() {
        when(geoplateformeClient.search(anyString(), any(), any(), anyInt())).thenAnswer(call -> {
            Thread.sleep(2000);
            return Fixtures.json("geoplateforme/search.json");
        });
        when(navitiaClient.getPlaces(anyString(), any(), any())).thenReturn(Fixtures.json("navitia/places.json"));

        SearchResult result = searchService.search("rivoli", 10, null, null);

        assertThat(result.places()).extracting(PlaceResult::name).contains("10 Rue de Rivoli (Paris)");
        verify(navitiaClient).getPlaces("rivoli", List.of("stop_area", "address", "poi"), 10);
    }

    @Test
    void theOthersAnswerOnceNavitiaIsNoLongerAsked() {
        when(stopSearch.search(anyString(), any(), any(), anyInt())).thenReturn(List.of(CHATELET));
        when(geoplateformeClient.search(anyString(), any(), any(), anyInt())).thenThrow(new IllegalStateException("503"));
        when(photonClient.search(anyString(), any(), any(), anyInt())).thenReturn(Fixtures.json("photon/search.json"));
        when(navitiaClient.getPlaces(anyString(), any(), any()))
            .thenThrow(new QuotaExceededException("Guest share of NAVITIA for PLACES used up", QuotaExceededException.GUEST_QUOTA_EXHAUSTED));

        SearchResult result = searchService.search("m13", 10, null, null);

        assertThat(result.lines()).extracting(LineSummary::id).containsExactly("C01383");
        assertThat(result.places()).extracting(PlaceResult::type).contains(PlaceResult.Type.STOP_AREA, PlaceResult.Type.POI);
    }

    @Test
    void leavesTheJourneysQuotaAloneWhenNothingIsFound() {
        when(geoplateformeClient.search(anyString(), any(), any(), anyInt())).thenReturn(Fixtures.json("geoplateforme/empty.json"));

        assertThat(searchService.search("xqzwv", 10, null, null).places()).isEmpty();
        assertThat(searchService.search("x", 10, null, null).places()).isEmpty();

        verify(navitiaClient, never()).getPlaces(anyString(), any(), any());
    }

    @Test
    void asksNavitiaForTheStopsTooWhenNoneIsFoundAndTheGeoplateformeFails() {
        when(geoplateformeClient.search(anyString(), any(), any(), anyInt())).thenThrow(new IllegalStateException("503"));
        when(navitiaClient.getPlaces(anyString(), any(), any())).thenReturn(Fixtures.json("navitia/places.json"));

        searchService.search("chatlet", 10, null, null);

        verify(navitiaClient).getPlaces("chatlet", List.of("stop_area", "address", "poi"), 10);
    }

    @Test
    void searchesTheStartOfATextTooLong() {
        searchService.search("Châtelet ".repeat(600), 10, null, null);

        String start = "chatelet ".repeat(11) + "c";
        verify(stopSearch).search(start, null, null, 10);
        verify(geoplateformeClient).search(start, null, null, 15);
        verify(photonClient).search(start, null, null, 15);
    }

    @Test
    void putsTheAddressesFirstForAHouseNumber() {
        PlaceResult address = new PlaceResult(PlaceResult.Type.ADDRESS, "address:1", "8 Rue de Rivoli 75004 Paris", 48.85, 2.36, null);
        PlaceResult rivoli = new PlaceResult(PlaceResult.Type.STOP_AREA, "IDFM:1", "Louvre - Rivoli (Paris 1er)", 48.8609, 2.3409, List.of());
        List<PlaceResult> stops = List.of(rivoli, rivoli, rivoli);

        assertThat(SearchService.merge("8 rue", stops, List.of(address), 3)).containsExactly(address, rivoli, rivoli);
        assertThat(SearchService.merge("rivoli", stops, List.of(address, address), 4)).containsExactly(rivoli, rivoli, address, address);
        assertThat(SearchService.merge("rivoli", stops, List.of(), 4)).containsExactly(rivoli, rivoli, rivoli);
    }

    @Test
    void putsWhatIsNamedAfterTheQueryBeforeWhatOnlyResemblesIt() {
        PlaceResult frachon = new PlaceResult(PlaceResult.Type.STOP_AREA, "IDFM:1", "Benoît Frachon (Bobigny)", 48.9, 2.44, List.of());
        PlaceResult fnac = new PlaceResult(PlaceResult.Type.POI, "osm:N1", "Fnac (Paris 1er)", 48.86, 2.35, null);
        PlaceResult chatelet = new PlaceResult(PlaceResult.Type.POI, "osm:N2", "Théâtre du Châtelet (Paris 1er)", 48.857, 2.346, null);

        assertThat(SearchService.merge("fnac", List.of(frachon), List.of(fnac), 4)).containsExactly(fnac, frachon);
        // Each word typed starts a word of the name, accents aside, the town aside
        assertThat(SearchService.namedAfter("theatre chat", chatelet)).isTrue();
        assertThat(SearchService.namedAfter("paris", fnac)).isFalse();

        // "gare de Becon": the stop area Bécon les Bruyères first, before the pharmacy named after the station
        PlaceResult becon = new PlaceResult(PlaceResult.Type.STOP_AREA, "IDFM:72124", "Bécon les Bruyères (Courbevoie)", 48.9, 2.27, List.of());
        PlaceResult pharmacy = new PlaceResult(PlaceResult.Type.POI, "osm:N3", "Pharmacie de la Gare de Bécon (Courbevoie)", 48.9, 2.27, null);
        PlaceResult bakery = new PlaceResult(PlaceResult.Type.POI, "osm:N4", "Boulangerie de la Gare (Courbevoie)", 48.9, 2.27, null);
        assertThat(SearchService.merge("gare de becon", List.of(becon), List.of(pharmacy, bakery), 4)).containsExactly(becon, pharmacy, bakery);
        // A place's own words all count
        assertThat(SearchService.namedAfter("gare de becon", bakery)).isFalse();
        assertThat(SearchService.namedAfter("gare", becon)).isFalse();
    }

    @Test
    void readsOpenStreetMapPlacesOfIleDeFrance() {
        List<PlaceResult> places = SearchService.toOsmPlaces(Fixtures.json("photon/search.json"));

        // Each Fnac once (a shop and its building), no station (the GTFS has it), no street, not Lyon's
        assertThat(places).extracting(PlaceResult::name)
            .containsExactly("Fnac (Paris 1er)", "Fnac (Paris 6e)", "Decathlon (Montreuil)", "Musée du Louvre (Paris 1er)");
        assertThat(places.getFirst()).isEqualTo(new PlaceResult(PlaceResult.Type.POI, "osm:N1345636994", "Fnac (Paris 1er)",
            48.8622, 2.3482, null, "1-7 Rue Pierre Lescot", "electronics"));
        assertThat(places.get(2).address()).isEqualTo("Place Hannah Arendt");
        assertThat(SearchService.town("75116", "Paris")).isEqualTo("Paris 16e");
        assertThat(SearchService.town("92100", "Boulogne-Billancourt")).isEqualTo("Boulogne-Billancourt");
    }

    @Test
    void takesThePlacesFromOpenStreetMapAndTheAddressesFromTheGeoplateforme() {
        when(stopSearch.search("fnac", 48.8512, 2.3456, 10)).thenReturn(List.of(
            new PlaceResult(PlaceResult.Type.STOP_AREA, "IDFM:1", "Benoît Frachon (Bobigny)", 48.9, 2.44, List.of())));
        when(geoplateformeClient.search("fnac", 48.85, 2.35, 15)).thenReturn(Fixtures.json("geoplateforme/search.json"));
        when(photonClient.search("fnac", 48.85, 2.35, 15)).thenReturn(Fixtures.json("photon/search.json"));

        SearchResult result = searchService.search("Fnac", 10, 48.8512, 2.3456);

        // Named after what is typed, the shops come before a stop only resembling it; the IGN's places aside
        assertThat(result.places()).extracting(PlaceResult::name).startsWith("Fnac (Paris 1er)", "Fnac (Paris 6e)", "Benoît Frachon (Bobigny)")
            .contains("8 Rue de Rivoli 75004 Paris").doesNotContain("Tour Eiffel (Paris 7e)");
    }

    @Test
    void keepsTheGeoplateformePlacesWhenPhotonFails() {
        when(geoplateformeClient.search(anyString(), any(), any(), anyInt())).thenReturn(Fixtures.json("geoplateforme/search.json"));
        when(photonClient.search(anyString(), any(), any(), anyInt())).thenThrow(new IllegalStateException("503"));

        SearchResult result = searchService.search("tour eiffel", 10, null, null);

        assertThat(result.places()).extracting(PlaceResult::name).startsWith("Tour Eiffel (Paris 7e)").contains("8 Rue de Rivoli 75004 Paris");
        verify(navitiaClient, never()).getPlaces(anyString(), any(), any());
    }

    @Test
    void findsTheClosestOfAKindNearTheCaller() {
        PlaceResult pharmacieStop = new PlaceResult(PlaceResult.Type.STOP_AREA, "IDFM:1", "Pharmacie (Évry)", 48.63, 2.44, List.of());
        when(stopSearch.search(anyString(), any(), any(), anyInt())).thenReturn(List.of(CHATELET, pharmacieStop, pharmacieStop));
        // The area only (about 200 m)
        when(photonClient.closest(List.of("amenity:pharmacy"), 48.858, 2.346, 3, 2.0)).thenReturn(Fixtures.json("photon/closest.json"));

        SearchResult result = searchService.search("Pharmacie", 3, 48.8581, 2.3459);

        // Then a stop named so, not one only resembling the word; the closest ones keep at least half
        assertThat(result.places()).extracting(PlaceResult::name)
            .containsExactly("Pharmacie Lafayette des Halles (Paris 1er)", "Pharmacie Rivoli - Saint Jacques (Paris 4e)", "Pharmacie (Évry)");
        assertThat(result.places().getFirst().category()).isEqualTo("pharmacy");
        // A name, not a kind: searched as any text
        assertThat(SearchService.categoryTags("pharmacie lafayette")).isNull();
        assertThat(SearchService.categoryTags("pharmacies")).containsExactly("amenity:pharmacy");
        assertThat(SearchService.categoryTags("hopitaux")).containsExactly("amenity:hospital");
    }

    @Test
    void sortsTheClosestOfAKindByHowFarTheyAreFromTheCaller() {
        when(stopSearch.search(anyString(), any(), any(), anyInt())).thenReturn(List.of());
        when(photonClient.closest(List.of("amenity:pharmacy"), 48.86, 2.35, 4, 2.0)).thenReturn(Fixtures.json("photon/closest.json"));

        // Photon gives Lafayette first; the caller stands by the Rivoli one
        SearchResult result = searchService.search("pharmacie", 4, 48.8591, 2.3500);

        assertThat(result.places()).extracting(PlaceResult::name)
            .containsExactly("Pharmacie Rivoli - Saint Jacques (Paris 4e)", "Pharmacie Lafayette des Halles (Paris 1er)");
    }

    @Test
    void logsWhatFailedWithoutWhatWasTypedNorWhere() {
        // A RestTemplate failure's message quotes the address called: the text typed and the position
        RuntimeException noAnswer = new org.springframework.web.client.ResourceAccessException(
            "I/O error on GET request for \"https://photon.komoot.io/api?q=12 rue de la paix&lat=48.87&lon=2.33\"");
        RuntimeException refused = org.springframework.web.client.HttpClientErrorException.create(
            org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests", new org.springframework.http.HttpHeaders(), new byte[0], null);

        assertThat(SearchService.failure(noAnswer)).isEqualTo("ResourceAccessException");
        assertThat(SearchService.failure(refused)).isEqualTo("TooManyRequests 429");
    }

    @Test
    void namesAPositionAfterItsAddress() {
        when(geoplateformeClient.reverse(48.8584, 2.347)).thenReturn(Fixtures.json("geoplateforme/reverse.json"));

        assertThat(searchService.reverse(48.85841, 2.34702)).contains(
            new PlaceResult(PlaceResult.Type.ADDRESS, "address:75101_4974_00002", "2 Rue Jean Lantier 75001 Paris", 48.8584, 2.347, null));
        // Too far: no address here
        when(geoplateformeClient.reverse(anyDouble(), eq(2.5))).thenReturn(Fixtures.json("geoplateforme/far.json"));
        assertThat(searchService.reverse(48.9, 2.5)).isEqualTo(Optional.empty());
    }
}
