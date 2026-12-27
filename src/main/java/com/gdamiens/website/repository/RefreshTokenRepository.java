package com.gdamiens.website.repository;

import com.gdamiens.website.model.RefreshToken;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Optional;

@Repository
public interface RefreshTokenRepository extends JpaRepository<RefreshToken, Long> {

    @Query("SELECT t FROM RefreshToken t JOIN FETCH t.user WHERE t.tokenHash = :tokenHash")
    Optional<RefreshToken> findByTokenHash(@Param("tokenHash") String tokenHash);

    /**
     * Has the other transactions changing the account's sessions wait for the end of this one: revoking several tokens
     * while another request rotates one of them would leave out the token it gives, or deadlock
     */
    @Query(value = "SELECT id FROM public.\"user\" WHERE id = :userId FOR NO KEY UPDATE", nativeQuery = true)
    Optional<Integer> lockSessions(@Param("userId") Integer userId);

    /**
     * Revokes a token unless it already is: of two requests using it at once, one only gets 1
     *
     * @return 1 when this call revoked it, 0 when it was revoked already
     */
    @Modifying
    @Query("UPDATE RefreshToken t SET t.revokedAt = :now WHERE t.id = :id AND t.revokedAt IS NULL")
    int revokeIfActive(@Param("id") Long id, @Param("now") OffsetDateTime now);

    /** Keeps the token given for a used one, in the database too: the used one's entity was read before it was revoked */
    @Modifying
    @Query("UPDATE RefreshToken t SET t.replacedBy = :successorId WHERE t.id = :id")
    void setReplacedBy(@Param("id") Long id, @Param("successorId") Long successorId);

    /** Revokes the token given for a used one, unless it has served itself */
    @Modifying
    @Query("""
        UPDATE RefreshToken t SET t.revokedAt = :now
        WHERE t.revokedAt IS NULL AND t.id = (SELECT used.replacedBy FROM RefreshToken used WHERE used.id = :id)
        """)
    void revokeSuccessor(@Param("id") Long id, @Param("now") OffsetDateTime now);

    @Modifying
    @Query("UPDATE RefreshToken t SET t.revokedAt = :now WHERE t.user.id = :userId AND t.revokedAt IS NULL")
    int revokeAllForUser(@Param("userId") Integer userId, @Param("now") OffsetDateTime now);

    @Query("SELECT count(t) FROM RefreshToken t WHERE t.user.id = :userId AND t.revokedAt IS NULL AND t.expiresAt > :now")
    long countActiveForUser(@Param("userId") Integer userId, @Param("now") OffsetDateTime now);

    @Modifying
    @Query("DELETE FROM RefreshToken t WHERE t.expiresAt < :before OR t.revokedAt < :before")
    int deleteObsolete(@Param("before") OffsetDateTime before);
}
