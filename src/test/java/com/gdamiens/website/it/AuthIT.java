package com.gdamiens.website.it;

import com.gdamiens.website.support.Api;
import com.gdamiens.website.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Tokens: guests, refresh token rotation, sign-out, no more passwords */
class AuthIT extends IntegrationTest {

    private static final AtomicInteger ADDRESS = new AtomicInteger();

    @Test
    void aGuestTokenOpensThePublicApiButNotAnAccount() {
        Api.Response response = api.post("/api/auth/guest");

        assertThat(response.status()).isEqualTo(200);
        JsonNode tokens = response.json();
        assertThat(tokens.has("refreshToken")).isFalse();
        assertThat(tokens.path("expiresIn").asLong()).isEqualTo(30L * 24 * 3600);

        Api guest = api.as(tokens.path("jwt").asString());
        assertThat(guest.get("/api/v2/lines/C01371").status()).isEqualTo(200);
        assertThat(guest.get("/api/v2/me").status()).isEqualTo(403);
        assertThat(guest.get("/api/v2/me/favorites").status()).isEqualTo(403);
    }

    @Test
    void theApiNeedsAToken() {
        assertThat(api.get("/api/v2/lines/C01371").status()).isEqualTo(401);
        assertThat(api.as("not-a-jwt").get("/api/v2/lines/C01371").status()).isEqualTo(401);
    }

    @Test
    void refreshTokensRotateAndAReuseRevokesThemAll() {
        SignedIn user = newUser();

        Api.Response first = api.post("/api/token/refresh", Map.of("refreshToken", user.refreshToken()));
        assertThat(first.status()).isEqualTo(200);
        String next = first.json().path("refreshToken").asString();
        assertThat(next).isNotEqualTo(user.refreshToken());
        assertThat(api.as(first.json().path("jwt").asString()).get("/api/v2/me").status()).isEqualTo(200);
        String last = refresh(next).json().path("refreshToken").asString();

        // The first token comes back once the one given for it has served: likely stolen, every token of the user is revoked
        assertThat(refresh(user.refreshToken()).status()).isEqualTo(401);
        assertThat(refresh(last).status()).isEqualTo(401);
    }

    @Test
    void aRefreshWhoseAnswerWasLostIsMadeAgain() {
        SignedIn user = newUser();
        Api admin = admin().api();
        long reuses = reuses(admin);
        String lost = refresh(user.refreshToken()).json().path("refreshToken").asString();

        // The application never got the answer: it sends the token it still has, twice in a row in a tunnel
        assertThat(refresh(user.refreshToken()).status()).isEqualTo(200);
        Api.Response again = refresh(user.refreshToken());

        assertThat(again.status()).isEqualTo(200);
        assertThat(api.as(again.json().path("jwt").asString()).get("/api/v2/me/sessions").json().path("active").asInt()).isEqualTo(1);
        String kept = again.json().path("refreshToken").asString();
        assertThat(refresh(kept).status()).isEqualTo(200);
        assertThat(reuses(admin)).isEqualTo(reuses);

        // Someone else holding the answer lost doesn't go unseen
        assertThat(refresh(lost).status()).isEqualTo(401);
        assertThat(reuses(admin)).isEqualTo(reuses + 1);
        assertThat(user.api().get("/api/v2/me/sessions").json().path("active").asInt()).isZero();
    }

    @Test
    void aSignOutAlsoClosesTheSessionOfALostAnswer() {
        SignedIn user = newUser();
        refresh(user.refreshToken());

        // Signed out with the token the application still has
        assertThat(api.post("/api/logout", Map.of("refreshToken", user.refreshToken())).status()).isEqualTo(204);

        assertThat(user.api().get("/api/v2/me/sessions").json().path("active").asInt()).isZero();
        assertThat(refresh(user.refreshToken()).status()).isEqualTo(401);
    }

    @Test
    void aTokenReplacedIsRefusedOnceSignedOutEverywhere() {
        SignedIn user = newUser();
        refresh(user.refreshToken());

        assertThat(user.api().delete("/api/v2/me/sessions").json().path("closed").asInt()).isEqualTo(1);

        assertThat(refresh(user.refreshToken()).status()).isEqualTo(401);
    }

    @Test
    void aTokenSentManyTimesAtOnceLeavesOneSessionAtMost() throws Exception {
        for (int round = 0; round < 10; round++) {
            SignedIn user = newUser();
            List<Callable<Integer>> uses = Collections.nCopies(6, () -> refresh(user.refreshToken()).status());
            try (ExecutorService devices = Executors.newFixedThreadPool(uses.size())) {
                for (Future<Integer> status : devices.invokeAll(uses)) {
                    assertThat(status.get()).isIn(200, 401);
                }
            }

            assertThat(user.api().get("/api/v2/me/sessions").json().path("active").asInt()).isLessThanOrEqualTo(1);
        }
    }

    /** At an address of its own: the sign-in endpoints are rate limited */
    private Api.Response refresh(String refreshToken) {
        return api.from("198.18.1." + ADDRESS.incrementAndGet()).post("/api/token/refresh", Map.of("refreshToken", refreshToken));
    }

    private static long reuses(Api admin) {
        return admin.get("/api/admin/stats/security").json().path("events").valueStream()
            .filter(count -> count.path("kind").asString().equals("REFRESH_TOKEN_REUSED"))
            .findFirst().orElseThrow().path("today").asLong();
    }

    @Test
    void signingOutRevokesTheRefreshToken() {
        SignedIn user = newUser();

        assertThat(api.post("/api/logout", Map.of("refreshToken", user.refreshToken())).status()).isEqualTo(204);

        assertThat(api.post("/api/token/refresh", Map.of("refreshToken", user.refreshToken())).status()).isEqualTo(401);
        // Signing out twice is fine
        assertThat(api.post("/api/logout", Map.of("refreshToken", user.refreshToken())).status()).isEqualTo(204);
    }

    @Test
    void refreshAndLogoutNeedAToken() {
        assertThat(api.post("/api/token/refresh", Map.of()).status()).isEqualTo(400);
        assertThat(api.post("/api/logout", Map.of()).status()).isEqualTo(400);
        assertThat(api.post("/api/token/refresh", Map.of("refreshToken", "unknown")).status()).isEqualTo(401);
    }

    @Test
    void passwordSignInIsGone() {
        assertThat(api.post("/api/signin", Map.of("username", "admin", "password", "secret")).status()).isEqualTo(401);
        assertThat(api.post("/api/signup", Map.of("username", "ada", "email", "ada@example.com", "password", "secret")).status())
            .isEqualTo(401);
    }

    @Test
    void authEndpointsAreRateLimitedPerAddress() {
        Api client = api.from("198.19.0.1");
        for (int i = 0; i < 10; i++) {
            assertThat(client.post("/api/auth/api-token", Map.of("token", "gdpat_wrong")).status()).isEqualTo(401);
        }

        Api.Response limited = client.post("/api/auth/api-token", Map.of("token", "gdpat_wrong"));

        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.header("Retry-After")).isNotNull();
        assertThat(limited.json().path("status").asInt()).isEqualTo(429);
        // Another address is not limited
        assertThat(api.post("/api/auth/api-token", Map.of("token", "gdpat_wrong")).status()).isEqualTo(401);
    }

    @Test
    void theIpv6AddressesOfASubscriberShareTheirLimit() {
        for (int i = 0; i < 10; i++) {
            assertThat(api.from("2001:db8:7:1::" + (i + 1)).post("/api/auth/api-token", Map.of("token", "gdpat_wrong")).status()).isEqualTo(401);
        }

        assertThat(api.from("2001:db8:7:1::ff").post("/api/auth/api-token", Map.of("token", "gdpat_wrong")).status()).isEqualTo(429);
        // The next subscriber is not limited
        assertThat(api.from("2001:db8:7:2::1").post("/api/auth/api-token", Map.of("token", "gdpat_wrong")).status()).isEqualTo(401);
    }
}
