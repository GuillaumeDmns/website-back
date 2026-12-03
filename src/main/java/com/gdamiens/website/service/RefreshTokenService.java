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

import java.time.OffsetDateTime;
import java.util.Optional;

/**
 * Opaque refresh tokens ({@link OpaqueTokens}): 256 random bits given to the client, only their SHA-256 hash is stored.
 * Each use rotates the token; reusing an already rotated token revokes every token of the user (likely theft).
 */
@Service
public class RefreshTokenService {

    private static final Logger LOGGER = LoggerFactory.getLogger(RefreshTokenService.class);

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

        refreshTokenRepository.save(new RefreshToken(user, OpaqueTokens.hash(rawToken), OffsetDateTime.now().plusDays(expireDays)));
        return rawToken;
    }

    /**
     * Consumes a refresh token.
     * @return the token's user if the token is valid, empty otherwise
     */
    @Transactional
    public Optional<User> consume(String rawToken) {
        OffsetDateTime now = OffsetDateTime.now();
        Optional<RefreshToken> token = refreshTokenRepository.findByTokenHash(OpaqueTokens.hash(rawToken));

        if (token.isEmpty() || token.get().isExpired(now)) {
            return Optional.empty();
        }

        User user = token.get().getUser();
        // Revoked in the database, not on the entity read above: two requests using the same token at once would both
        // find it valid, and each get a new one
        if (token.get().isRevoked() || refreshTokenRepository.revokeIfActive(token.get().getId(), now) == 0) {
            LOGGER.warn("Revoked refresh token reused for user {}, revoking all its tokens", user.getId());
            refreshTokenRepository.revokeAllForUser(user.getId(), now);
            securityEvents.record(SecurityEvents.Kind.REFRESH_TOKEN_REUSED);
            return Optional.empty();
        }

        return Optional.of(user);
    }

    @Transactional
    public void revoke(String rawToken) {
        refreshTokenRepository.findByTokenHash(OpaqueTokens.hash(rawToken))
            .filter(token -> !token.isRevoked())
            .ifPresent(token -> token.setRevokedAt(OffsetDateTime.now()));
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
