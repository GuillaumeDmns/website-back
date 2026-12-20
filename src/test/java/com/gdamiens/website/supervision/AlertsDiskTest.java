package com.gdamiens.website.supervision;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AlertsDiskTest {

    private static final long GB = 1024L * 1024 * 1024;

    @Test
    void saysTheNextImportLacksRoom() {
        assertThat(Alerts.diskText(5 * GB, 6 * GB, false))
            .contains("Moins de 6 Go libres sur le disque : l'import GTFS sera refusé");
        assertThat(Alerts.diskText(7 * GB, 8 * GB, false)).get().asString().startsWith("Moins de 8 Go");
    }

    @Test
    void saysNothingWithEnoughRoom() {
        assertThat(Alerts.diskText(6 * GB, 6 * GB, false)).isEmpty();
    }

    @Test
    void saysNothingWhileAnImportFillsTheDisk() {
        assertThat(Alerts.diskText(5 * GB, 6 * GB, true)).isEmpty();
    }
}
