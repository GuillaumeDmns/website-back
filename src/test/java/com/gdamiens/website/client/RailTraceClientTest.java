package com.gdamiens.website.client;

import com.gdamiens.website.client.RailTraceClient.RailTrace;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RailTraceClientTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final LocalDate TODAY = LocalDate.parse("2026-12-10");

    /** A feature of the export, as IDFM's dataset gives it ({@code select=idrefligc,extcode,date_mes}) */
    private static String feature(String code, String externalCode, String opened, String geometry) {
        return """
            {"type": "Feature", "geometry": %s,
             "properties": {"idrefligc": %s, "extcode": %s, "date_mes": %s}}"""
            .formatted(geometry, quoted(code), quoted(externalCode), quoted(opened));
    }

    private static String quoted(String value) {
        return value == null ? "null" : "\"" + value + "\"";
    }

    private static final String LINE = "{\"type\": \"LineString\", \"coordinates\": [[2.347, 48.8584], [2.373, 48.8443]]}";

    private static List<RailTrace> traces(String... features) {
        JsonNode export = JSON.readTree("{\"type\": \"FeatureCollection\", \"features\": [" + String.join(",", features) + "]}");
        return RailTraceClient.traces(export, TODAY);
    }

    @Test
    void givesEachSectionItsLinesRouteId() {
        List<RailTrace> traces = traces(feature("C01371", "100110001:1", "1900-07-19T00:00:00+00:00", LINE));

        assertThat(traces).hasSize(1);
        assertThat(traces.getFirst().routeId()).isEqualTo("IDFM:C01371");
        assertThat(traces.getFirst().points()).containsExactly(new double[]{2.347, 48.8584}, new double[]{2.373, 48.8443});
    }

    @Test
    void aMalformedCodeTakesTheOneOfItsLinesOtherSections() {
        List<RailTrace> traces = traces(
            feature("C01739", "800:J", "1892-06-01T00:00:00+00:00", LINE),
            // A section of the J in the dataset of October 2026
            feature("C0173", "800:J", null, LINE),
            // The TER's external code is several lines': left out
            feature("NR", "800:TER", "1846-06-20T00:00:00+00:00", LINE),
            feature("C01745", "800:TER", "1849-01-03T00:00:00+00:00", LINE),
            feature("C01857", "800:TER", "1843-05-05T00:00:00+00:00", LINE),
            feature(null, null, null, LINE));

        assertThat(traces).extracting(RailTrace::routeId).containsExactly("IDFM:C01739", "IDFM:C01739", "IDFM:C01745", "IDFM:C01857");
    }

    @Test
    void leavesOutASectionNotOpenYet() {
        List<RailTrace> traces = traces(
            feature("C02833", "NR", "2026-12-13T00:00:00+00:00", LINE),
            feature("C02666", "NR", "2026-12-10T00:00:00+00:00", LINE),
            // A date not understood: drawn
            feature("C01384", "100110014:14", "bientôt", LINE));

        assertThat(traces).extracting(RailTrace::routeId).containsExactly("IDFM:C02666", "IDFM:C01384");
    }

    @Test
    void readsMultiLineStringsAndSkipsBrokenPoints() {
        List<RailTrace> traces = traces(
            feature("C01742", "810:A", null, """
                {"type": "MultiLineString", "coordinates": [[[2.43, 48.847], [2.46, 48.82]], [[2.5, 48.8], ["x", 48.7]]]}"""),
            feature("C01742", "810:A", null, "{\"type\": \"Point\", \"coordinates\": [2.43, 48.847]}"),
            feature("C01742", "810:A", null, "null"));

        // The second line keeps a single point: no line
        assertThat(traces).hasSize(1);
        assertThat(traces.getFirst().points()).hasSize(2);
    }

    @Test
    void readsTheDatasetsVersion() {
        assertThat(Opendatasoft.dataDate(JSON.readTree("{\"metas\": {\"default\": {\"data_processed\": \"2026-10-21T15:46:08+00:00\"}}}")))
            .contains(Instant.parse("2026-10-21T15:46:08Z"));
        assertThat(Opendatasoft.dataDate(JSON.readTree("{\"metas\": {\"default\": {\"modified\": \"2026-10-20T10:00:00Z\"}}}")))
            .contains(Instant.parse("2026-10-20T10:00:00Z"));
        assertThat(Opendatasoft.dataDate(JSON.readTree("{\"metas\": {\"default\": {\"data_processed\": \"hier\"}}}"))).isEmpty();
        assertThat(Opendatasoft.dataDate(null)).isEmpty();
    }
}
