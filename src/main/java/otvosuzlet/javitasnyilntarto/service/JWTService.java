package otvosuzlet.javitasnyilntarto.service;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import otvosuzlet.javitasnyilntarto.dto.TokensResponseDTO;
import otvosuzlet.javitasnyilntarto.model.MyUserDetails;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Issues signed access and refresh JWTs, validates them, and tracks per-user invalidation
 * times so tokens issued before a logout are rejected.
 */
@Service
public class JWTService {
    private static final Logger logger = LoggerFactory.getLogger("fileLogger");

    private final Map<String, Instant> userInvalidationTimes = new ConcurrentHashMap<>();

    private final String secretKey;

    private final long accessTokenTtlMs;

    private final long refreshTokenTtlMs;

    /**
     * Creates the signing service from the configured Base64-encoded secret and token lifetimes.
     *
     * @param secretKeyBase64 the Base64-encoded HMAC signing key
     * @param accessTokenTtlMs the access-token lifetime in milliseconds
     * @param refreshTokenTtlMs the refresh-token lifetime in milliseconds
     * @throws IllegalStateException if the secret is missing or blank
     */
    public JWTService(
            @Value("${jwt.secret-base64}") String secretKeyBase64,
            @Value("${jwt.access-token-ttl-ms}") long accessTokenTtlMs,
            @Value("${jwt.refresh-token-ttl-ms}") long refreshTokenTtlMs
    ) {
        this.accessTokenTtlMs = accessTokenTtlMs;
        this.refreshTokenTtlMs = refreshTokenTtlMs;

        if (secretKeyBase64 == null || secretKeyBase64.isBlank()) {
            throw new IllegalStateException(
                "JWT secret key is not configured. Please set the JWT_SECRET_BASE64 environment variable "
                + "to a Base64-encoded 256-bit key. A random key cannot be used in production because "
                + "it would invalidate all existing tokens on every restart."
            );
        }
        this.secretKey = secretKeyBase64.trim();
        logger.info("Using provided JWT signing key.");
    }

    /**
     * Generates both access and refresh tokens for a given user.
     *
     * @param user The user for whom to generate the tokens.
     * @return A DTO containing the newly generated access and refresh tokens.
     */
    public TokensResponseDTO generateTokens(UserDetails user) {
        String accessToken = generateAccessToken(user);
        String refreshToken = generateRefreshToken(user.getUsername());

        return new TokensResponseDTO(accessToken, refreshToken);
    }

    private String generateAccessToken(UserDetails user) {
        long cMilis = System.currentTimeMillis();
        Date now = new Date(cMilis);
        Date expiry = new Date(cMilis + accessTokenTtlMs);
        Map<String, Object> claims = new HashMap<>();
        claims.put("token_type", "access");
        claims.put("userId", ((MyUserDetails) user).getId());

        List<String> roles = user.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .toList();
        claims.put("authorities", roles);

        return Jwts.builder()
                .claims(claims)
                .subject(user.getUsername())
                .issuedAt(now)
                .expiration(expiry)
                // Every issued token must be unique. The claims above are only as precise as
                // the second, and HMAC signing is deterministic, so without this two tokens
                // minted for the same user inside one second are byte-identical — harmless
                // for an access token, fatal for a refresh token, which is stored under a
                // unique hash and would fail the insert.
                .id(UUID.randomUUID().toString())
                .signWith(getKey())
                .compact();
    }

    private String generateRefreshToken(String username) {
        long cMilis = System.currentTimeMillis();
        Date now = new Date(cMilis);
        Date expiry = new Date(cMilis + refreshTokenTtlMs);
        Map<String, Object> claims = new HashMap<>();
        claims.put("token_type", "refresh");
        return Jwts.builder()
                .claims(claims)
                .subject(username)
                .issuedAt(now)
                .expiration(expiry)
                // See generateAccessToken: two devices acting in the same second used to
                // produce the same token, and the second insert violated
                // refresh_tokens_token_hash_key.
                .id(UUID.randomUUID().toString())
                .signWith(getKey())
                .compact();
    }

    private SecretKey getKey() {
        byte[] keyBytes = Decoders.BASE64.decode(secretKey);
        return Keys.hmacShaKeyFor(keyBytes);
    }

    /**
     * Extracts the user ID from a given token.
     *
     * @param token The JWT string.
     * @return The user ID embedded in the token's claims.
     */
    public Integer extractUserId(String token) {
        return extractClaim(token, claims -> claims.get("userId", Integer.class));
    }

    /**
     * Extracts the username (subject) from a given token.
     *
     * @param token The JWT string.
     * @return The username embedded in the token.
     */
    public String extractUserName(String token) {
        return extractClaim(token, Claims::getSubject);
    }

    /**
     * Extracts the token type from a given token.
     *
     * @param token The JWT string.
     * @return The token type embedded in the token's claims.
     */
    public String extractTokenType(String token) {
        return extractClaim(token, claims -> claims.get("token_type", String.class));
    }

    /**
     * Validates an access token against the provided UserDetails.
     * Ensures the token's subject matches the username, the token is not expired,
     * and it has the correct "access" type.
     *
     * @param token The JWT string to validate.
     * @param userDetails The user details to match against the token.
     * @return True if the token is valid, otherwise false.
     */
    public boolean validateAccessToken(String token, UserDetails userDetails) {
        final String userName = extractUserName(token);

        return userName.equals(userDetails.getUsername())
                && !isTokenExpired(token)
                && "access".equals(extractTokenType(token));
    }

    /**
     * Invalidates all existing tokens for the given user by recording the current time
     * as the invalidation point. Any tokens issued before this time will be rejected
     * on subsequent validation attempts.
     *
     * @param userId The ID of the user whose tokens should be invalidated.
     */
    public void invalidateTokensForUserId(Integer userId) {
        userInvalidationTimes.put(userId.toString(), Instant.now());
    }

    /**
     * Checks if a given token has expired.
     *
     * @param token The JWT string.
     * @return True if the token's expiration date is before the current date, false otherwise.
     */
    public boolean isTokenExpired(String token) {
        return extractExpiration(token).before(new Date());
    }

    /**
     * Extracts the expiration date from a given token.
     *
     * @param token The JWT string.
     * @return The expiration date of the token.
     */
    public Date extractExpiration(String token) {
        return extractClaim(token, Claims::getExpiration);
    }

    /**
     * Extracts the authorities from a given token.
     *
     * @param token The JWT string.
     * @return The authorities embedded in the token's claims.
     */
    @SuppressWarnings("unchecked")
    public Collection<GrantedAuthority> extractAuthorities(String token) {
        return extractClaim(token, claims -> {
            List<String> roles = claims.get("authorities", List.class);
            if (roles == null) {
                return Collections.emptyList();
            }
            return roles.stream()
                .map(SimpleGrantedAuthority::new)
                .collect(Collectors.toList());
        });
    }

    /**
     * Validates an access token without requiring a UserDetails object.
     * Ensures the token is not expired, and it has the correct "access" type.
     *
     * @param token The JWT string to validate.
     * @return True if the token is valid, otherwise false.
     */
    public boolean validateToken(String token) {
        try {
            if (!(!isTokenExpired(token) && "access".equals(extractTokenType(token)))) {
                return false;
            }

            Integer userId = extractClaim(token, claims -> claims.get("userId", Integer.class));
            if (userId != null && userInvalidationTimes.containsKey(userId.toString())) {
                Instant invalidationTime = userInvalidationTimes.get(userId.toString());
                Instant tokenIssuedAt = extractClaim(token, Claims::getIssuedAt).toInstant();
                // A one-second buffer absorbs clock skew between the issuing and current clocks.
                if (tokenIssuedAt.plusSeconds(1).isBefore(invalidationTime)) {
                    logger.info("Rejecting invalidated token. Token issued at: {}, Invalidation time: {}",
                            tokenIssuedAt, invalidationTime);
                    return false;
                }
            }

            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private <T> T extractClaim(String token, Function<Claims, T> claimResolver) {
        final Claims claims = extractAllClaims(token);
        return claimResolver.apply(claims);
    }

    private Claims extractAllClaims(String token) {
        return Jwts.parser()
                .verifyWith(getKey())
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }
}
