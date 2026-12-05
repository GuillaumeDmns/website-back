package com.gdamiens.website.service;

import com.gdamiens.website.service.AdminStatsService.SiteCheck;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** A site that doesn't answer is asked once more before the check counts it down */
class SiteCheckRetryTest {

    private static final String URL = "https://admin.example/";

    private final AtomicInteger pauses = new AtomicInteger();

    private SiteCheck checkTwice(SiteCheck... answers) {
        Deque<SiteCheck> left = new ArrayDeque<>(List.of(answers));
        return AdminStatsService.checkTwice(URL, url -> left.removeFirst(), pauses::incrementAndGet);
    }

    private static SiteCheck answered(int status) {
        return new SiteCheck(URL, status, 80L, null, null);
    }

    private static SiteCheck noAnswer(String error) {
        return new SiteCheck(URL, null, null, null, error);
    }

    @Test
    void anAnswerIsKeptWithoutAskingAgain() {
        assertThat(checkTwice(answered(200)).status()).isEqualTo(200);
        assertThat(pauses).hasValue(0);
    }

    @Test
    void aServerErrorIsAnAnswer() {
        assertThat(checkTwice(answered(503)).status()).isEqualTo(503);
        assertThat(pauses).hasValue(0);
    }

    @Test
    void aBlipIsForgottenWhenTheSecondTryAnswers() {
        SiteCheck check = checkTwice(noAnswer("HttpConnectTimeoutException: HTTP connect timed out"), answered(200));

        assertThat(check.status()).isEqualTo(200);
        assertThat(pauses).hasValue(1);
    }

    @Test
    void downWhenNeitherTryAnswersWithTheLastError() {
        SiteCheck check = checkTwice(noAnswer("HttpConnectTimeoutException: HTTP connect timed out"), noAnswer("ConnectException"));

        assertThat(check.status()).isNull();
        assertThat(check.error()).isEqualTo("ConnectException");
        assertThat(pauses).hasValue(1);
    }
}
