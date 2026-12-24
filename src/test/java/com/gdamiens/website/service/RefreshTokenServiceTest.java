package com.gdamiens.website.service;

import com.gdamiens.website.supervision.TaskJournal;
import com.gdamiens.website.model.RefreshToken;
import com.gdamiens.website.model.User;
import com.gdamiens.website.repository.RefreshTokenRepository;
import com.gdamiens.website.security.SecurityEvents;
import com.gdamiens.website.utils.OpaqueTokens;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RefreshTokenServiceTest {

    private final RefreshTokenRepository repository = mock(RefreshTokenRepository.class);

    private final SecurityEvents events = new SecurityEvents(Clock.systemUTC());

    private final RefreshTokenService service = new RefreshTokenService(repository, events, new TaskJournal(java.time.Clock.systemUTC()));

    private final User user = mock(User.class);

    private static final Long USED = 12L;

    private static final Long LOST = 13L;

    private static final Long NEXT = 14L;

    @BeforeEach
    void savedTokensGetAnId() {
        RefreshToken next = mock(RefreshToken.class);
        when(next.getId()).thenReturn(NEXT);
        when(repository.save(any())).thenReturn(next);
    }

    private RefreshToken stored() {
        RefreshToken token = mock(RefreshToken.class);
        when(token.getId()).thenReturn(USED);
        when(token.getUser()).thenReturn(user);
        when(user.getId()).thenReturn(3);
        when(repository.findByTokenHash(OpaqueTokens.hash("raw"))).thenReturn(Optional.of(token));
        return token;
    }

    /** The token already used, [ago], [successor] given for it */
    private void used(Duration ago, Long successor) {
        RefreshToken token = stored();
        when(token.isRevoked()).thenReturn(true);
        when(token.getRevokedAt()).thenReturn(OffsetDateTime.now().minus(ago));
        when(token.getReplacedBy()).thenReturn(successor);
    }

    @Test
    void aTokenIsRevokedInTheDatabaseAsItIsUsed() {
        stored();
        when(repository.revokeIfActive(eq(USED), any(OffsetDateTime.class))).thenReturn(1);

        assertThat(service.rotate("raw")).get().extracting(RefreshTokenService.Rotated::user).isEqualTo(user);
        verify(repository).setReplacedBy(USED, NEXT);
        verify(repository, never()).revokeAllForUser(any(), any());
        assertThat(reuses()).isZero();
    }

    @Test
    void ofTwoRequestsUsingATokenAtOnceTheSecondIsAReuse() {
        // Both read it valid; the database revokes it once only
        stored();
        when(repository.revokeIfActive(eq(USED), any(OffsetDateTime.class))).thenReturn(0);

        assertThat(service.rotate("raw")).isEmpty();
        verify(repository).revokeAllForUser(eq(3), any(OffsetDateTime.class));
        verify(repository, never()).save(any());
    }

    @Test
    void aTokenJustUsedIsAcceptedAgainWhileTheOneGivenForItNeverServed() {
        used(Duration.ofSeconds(90), LOST);
        when(repository.revokeIfActive(eq(LOST), any(OffsetDateTime.class))).thenReturn(1);

        assertThat(service.rotate("raw")).get().extracting(RefreshTokenService.Rotated::user).isEqualTo(user);
        // The answer may be lost again: the token used now stands for the last one given
        verify(repository).setReplacedBy(USED, NEXT);
        verify(repository, never()).revokeAllForUser(any(), any());
        assertThat(reuses()).isZero();
    }

    @Test
    void aTokenUsedAgainAfterTheOneGivenForItServedRevokesThemAll() {
        // Used, signed out, or taken by another request at the same time: it is active no more
        used(Duration.ofSeconds(1), LOST);
        when(repository.revokeIfActive(eq(LOST), any(OffsetDateTime.class))).thenReturn(0);

        assertReused();
    }

    @Test
    void aTokenUsedAgainTooLateRevokesThemAll() {
        used(RefreshTokenService.ANSWER_LOST.plusSeconds(1), LOST);
        when(repository.revokeIfActive(eq(LOST), any(OffsetDateTime.class))).thenReturn(1);

        assertReused();
        verify(repository, never()).revokeIfActive(any(), any());
    }

    @Test
    void aTokenSignedOutIsNeverAcceptedAgain() {
        // Revoked without being replaced, a moment ago
        used(Duration.ofSeconds(1), null);

        assertReused();
        verify(repository, never()).revokeIfActive(any(), any());
    }

    private void assertReused() {
        assertThat(service.rotate("raw")).isEmpty();
        verify(repository).revokeAllForUser(eq(3), any(OffsetDateTime.class));
        verify(repository, never()).save(any());
        // The administration's security page shows it
        assertThat(reuses()).isEqualTo(1);
    }

    private long reuses() {
        return events.counts().stream().filter(count -> count.kind() == SecurityEvents.Kind.REFRESH_TOKEN_REUSED)
            .findFirst().orElseThrow().today();
    }
}
