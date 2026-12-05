package com.gdamiens.website.supervision;

import com.gdamiens.website.client.ApiQuota;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.EnumMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DailySummaryTest {

    @Test
    void saysTheDayBeforeInAFewLines() {
        Map<ApiQuota.Api, Integer> prim = new EnumMap<>(ApiQuota.Api.class);
        prim.put(ApiQuota.Api.STOP_MONITORING, 12_345);
        prim.put(ApiQuota.Api.NAVITIA, 1);
        prim.put(ApiQuota.Api.DISRUPTIONS_BULK, 0);

        String text = DailySummary.text(new DailySummary.Figures(LocalDate.of(2026, 12, 3), 42, 1, 0, prim, 0, 3, 7, 1, 0));

        assertThat(text).isEqualTo("""
            Utilisateurs : 42 comptes, 1 appareil invité, 0 visiteur des sites
            PRIM : 12 346 appels (passages 12 345, Navitia 1)
            Serveur : 0 erreur, 3 avertissements en 24 h
            App : 7 erreurs (tous appareils)
            Alertes : 1 levée en 24 h, aucune en cours""");
    }
}
