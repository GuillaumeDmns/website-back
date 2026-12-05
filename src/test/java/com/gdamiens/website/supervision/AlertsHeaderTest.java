package com.gdamiens.website.supervision;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** ntfy's title travels in a header: accents RFC 2047 encoded, else they arrive as "R�sum�" */
class AlertsHeaderTest {

    @Test
    void keepsAnAsciiTitleAsItIs() {
        assertThat(Alerts.headerText("Administration")).isEqualTo("Administration");
    }

    @Test
    void encodesATitleWithAccents() {
        String header = Alerts.headerText("Résumé d'hier");

        assertThat(header).startsWith("=?UTF-8?B?").endsWith("?=").isASCII();
        String encoded = header.substring("=?UTF-8?B?".length(), header.length() - 2);
        assertThat(new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8)).isEqualTo("Résumé d'hier");
    }
}
