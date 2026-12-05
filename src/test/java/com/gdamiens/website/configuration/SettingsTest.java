package com.gdamiens.website.configuration;

import com.gdamiens.website.exceptions.CustomException;
import com.gdamiens.website.security.RateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class SettingsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ApplicationProperties properties = new ApplicationProperties();

    private final RateLimiter rateLimiter = mock(RateLimiter.class);

    private final Settings settings = new Settings(properties, mock(NamedParameterJdbcTemplate.class), rateLimiter, Clock.systemUTC());

    @Test
    void putsTheValueIntoTheConfigurationAndBack() {
        settings.set("apps.disabled-features", JSON.valueToTree(List.of("vehicles")));
        settings.set("quota.guest-share", JSON.valueToTree(0.05));

        assertThat(properties.getApps().getDisabledFeatures()).containsExactly("vehicles");
        assertThat(properties.getQuota().getGuestShare()).isEqualTo(0.05);
        verifyNoInteractions(rateLimiter);

        Settings.Setting reset = settings.reset("quota.guest-share");

        assertThat(properties.getQuota().getGuestShare()).isEqualTo(0.15);
        assertThat(reset.updatedAt()).isNull();
        assertThat(reset.value().asDouble()).isEqualTo(0.15);
    }

    @Test
    void startsTheCountsAgainWhenALimitChanges() {
        settings.set("budget.guest-journeys-per-day", JSON.valueToTree(5));

        assertThat(properties.getBudget().getGuestJourneysPerDay()).isEqualTo(5);
        verify(rateLimiter).clear();
    }

    @Test
    void checksTheValues() {
        assertThatThrownBy(() -> settings.set("apps.min-versions", JSON.valueToTree(Map.of("android", "1.2"))))
            .isInstanceOf(CustomException.class);
        assertThatThrownBy(() -> settings.set("apps.min-versions", JSON.valueToTree(Map.of("Android!", "1.2.3"))))
            .isInstanceOf(CustomException.class);
        assertThatThrownBy(() -> settings.set("apps.notice", JSON.valueToTree(Map.of("fr", "x".repeat(301)))))
            .isInstanceOf(CustomException.class);
        assertThatThrownBy(() -> settings.set("apps.disabled-features", JSON.valueToTree(List.of("Vehicles"))))
            .isInstanceOf(CustomException.class);
        assertThatThrownBy(() -> settings.set("rate-limit.user-per-minute", JSON.valueToTree(1.5)))
            .isInstanceOf(CustomException.class);
        assertThatThrownBy(() -> settings.set("nope", JSON.valueToTree(1))).isInstanceOf(CustomException.class);

        settings.set("apps.min-versions", JSON.valueToTree(Map.of("android", "1.2.3")));
        assertThat(properties.getApps().getMinVersions()).containsEntry("android", "1.2.3");
    }

    @Test
    void listsEveryoneWithItsDefault() {
        settings.set("rate-limit.user-per-minute", JSON.valueToTree(200));

        assertThat(settings.all()).filteredOn(setting -> setting.key().equals("rate-limit.user-per-minute")).singleElement()
            .satisfies(setting -> {
                assertThat(setting.value().asInt()).isEqualTo(200);
                assertThat(setting.defaultValue().asInt()).isEqualTo(120);
                assertThat(setting.updatedAt()).isNotNull();
            });
        assertThat(settings.all()).hasSize(12);
    }
}
