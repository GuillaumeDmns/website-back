package com.gdamiens.website.service;

import com.gdamiens.website.supervision.TaskJournal;
import com.gdamiens.website.model.RefreshToken;
import com.gdamiens.website.model.User;
import com.gdamiens.website.repository.RefreshTokenRepository;
import com.gdamiens.website.security.SecurityEvents;
import com.gdamiens.website.utils.OpaqueTokens;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;

/**
 * Opaque refresh tokens ({@link OpaqueTokens}): 256 random bits given to the client, only their SHA-256 hash is stored.
 * Each use rotates the token; reusing an already rotated token revokes every token of the user (likely theft), but just
 * after its rotation while the token given for it never served: the answer was lost on the way ({@link #ANSWER_LOST}).
 */
@Service
public class RefreshTokenService {

    private static final Logger LOGGER = LoggerFactory.getLogger(RefreshTokenService.class);

    /**
     * How long after its use a token is still accepted while the one given for it never served: a phone entering a tunnel
     * as its tokens are renewed never gets the answer, and sends the token it still has at its next request
     */
    static final Duration ANSWER_LOST = Duration.ofMinutes(2);

    private final RefreshTokenRepository refreshTokenRepository;

    @Value("${security.jwt.refresh-token.expire-days:60}")
    private long expireDays;

    private final SecurityEvents securityEvents;

    private final TaskJournal tasks;

    public RefreshTokenService(RefreshTokenRepository refreshTokenRepository, SecurityEvents securityEvents, TaskJournal tasks) {
        this.tasks = tasks;
        this.refreshTokenRepository = refreshTokenRepository;
        this.securityEvents = securityEvents;
    }

    /**
     * Creates a new refresh token for the user.
     * @return the raw token, to give to the client
     */
    @Transactional
    public String issue(User user) {
        String rawToken = OpaqueTokens.generate("");
        save(user, rawToken);
        return rawToken;
    }

    private RefreshToken save(User user, String rawToken) {
        return refreshTokenRepository.save(new RefreshToken(user, OpaqueTokens.hash(rawToken), OffsetDateTime.now().plusDays(expireDays)));
    }

    /**
     * @param refreshToken the raw token given for the one used, to give to the client
     */
    public record Rotated(User user, String refreshToken) {
    }

    /**
     * Uses a refresh token: it is replaced by a new one.
     * @return the token's user and its new token if the token is valid, empty otherwise
     */
    @Transactional
    public Optional<Rotated> rotate(String rawToken) {
        OffsetDateTime now = OffsetDateTime.now();
        Optional<RefreshToken> token = refreshTokenRepository.findByTokenHash(OpaqueTokens.hash(rawToken));

        if (token.isEmpty() || token.get().isExpired(now)) {
            return Optional.empty();
        }

        User user = token.get().getUser();
        refreshTokenRepository.lockSessions(user.getId());
        // The token to revoke: the one used, or the one given for it when that one never reached the client. Revoked in the
        // database, not on the entity read above: two requests using the same token at once would both find it valid, and
        // each get a new one
        Long current = token.get().isRevoked() ? lostSuccessor(token.get(), now) : token.get().getId();
        if (current == null || refreshTokenRepository.revokeIfActive(current, now) == 0) {
            LOGGER.warn("Revoked refresh token reused for user {}, revoking all its tokens", user.getId());
            refreshTokenRepository.revokeAllForUser(user.getId(), now);
            securityEvents.record(SecurityEvents.Kind.REFRESH_TOKEN_REUSED);
            return Optional.empty();
        }
        if (token.get().isRevoked()) {
            LOGGER.info("Refresh token of user {} used again, the one given for it having never served: replaced", user.getId());
        }

        String newToken = OpaqueTokens.generate("");
        refreshTokenRepository.setReplacedBy(token.get().getId(), save(user, newToken).getId());
        return Optional.of(new Rotated(user, newToken));
    }

    /**
     * The token given for a used one, when the client may never have got it. Only an active one is taken back: once it
     * served, signed out or was closed with all the account's sessions, it is active no more.
     *
     * @return null when the used token is too old, or was revoked without being replaced (sign-out)
     */
    private static Long lostSuccessor(RefreshToken used, OffsetDateTime now) {
        return used.getRevokedAt().isBefore(now.minus(ANSWER_LOST)) ? null : used.getReplacedBy();
    }

    /** Signs out: the token no longer renews anything, nor the one given for it when the client never got it */
    @Transactional
    public void revoke(String rawToken) {
        OffsetDateTime now = OffsetDateTime.now();
        refreshTokenRepository.findByTokenHash(OpaqueTokens.hash(rawToken)).ifPresent(token -> {
            refreshTokenRepository.lockSessions(token.getUser().getId());
            if (refreshTokenRepository.revokeIfActive(token.getId(), now) == 0) {
                refreshTokenRepository.revokeSuccessor(token.getId(), now);
            }
        });
    }

    /** Sessions of the user still usable (not revoked, not expired): one per device signed in */
    public long countActive(User user) {
        return refreshTokenRepository.countActiveForUser(user.getId(), OffsetDateTime.now());
    }

    /**
     * Closes every session of the user (all its devices): their refresh tokens no longer renew anything, and their
     * access tokens end within the hour
     *
     * @return sessions closed
     */
    @Transactional
    public int revokeAll(User user) {
        refreshTokenRepository.lockSessions(user.getId());
        return refreshTokenRepository.revokeAllForUser(user.getId(), OffsetDateTime.now());
    }

    @Scheduled(cron = "0 0 4 * * *", zone = "Europe/Paris")
    @Transactional
    public int deleteObsoleteTokens() {
        return tasks.run("sessions-cleanup", () -> {
            // Revoked tokens are kept a few days to detect their reuse
            int deleted = refreshTokenRepository.deleteObsolete(OffsetDateTime.now().minusDays(7));
            LOGGER.info("Deleted {} obsolete refresh tokens", deleted);
            return deleted;
        });
    }
}
