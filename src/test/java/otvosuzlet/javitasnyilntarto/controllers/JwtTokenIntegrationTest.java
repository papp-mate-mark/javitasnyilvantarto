package otvosuzlet.javitasnyilntarto.controllers;

import static org.hamcrest.Matchers.hasItems;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.crypto.SecretKey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import otvosuzlet.javitasnyilntarto.dto.LoginRequestDto;
import otvosuzlet.javitasnyilntarto.enums.UserAuthorities;
import otvosuzlet.javitasnyilntarto.model.User;
import otvosuzlet.javitasnyilntarto.repository.UserRepository;
import otvosuzlet.javitasnyilntarto.service.JWTService;

/**
 * End-to-end integration tests for JWT verification and chained refresh-token rotation,
 * driving the real security filter chain and controller endpoints through MockMvc.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(JwtTokenIntegrationTest.TestController.class)
class JwtTokenIntegrationTest {

    /**
     * Test-only controller exposing an authenticated endpoint whose response proves which
     * principal and authorities the JWT filter derived from the bearer token.
     */
    @TestConfiguration
    static class TestController {
        @RestController
        @RequestMapping("/api/jwt-test")
        static class TestEndpoint {
            @GetMapping("/me")
            public ResponseEntity<Map<String, Object>> me(Authentication authentication) {
                List<String> authorities = authentication.getAuthorities().stream()
                        .map(GrantedAuthority::getAuthority)
                        .sorted()
                        .toList();
                return ResponseEntity.ok(Map.of(
                        "username", authentication.getName(),
                        "authorities", authorities
                ));
            }
        }
    }

    private static final String TEST_PASSWORD = "testPassword123";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JWTService jwtService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder(12);

    @Value("${jwt.secret-base64}")
    private String configuredSecretBase64;

    private String testUsername;
    private SecretKey configuredKey;
    private SecretKey wrongKey;
    private User testUser;

    @BeforeEach
    void setUp() {
        configuredKey = Keys.hmacShaKeyFor(Decoders.BASE64.decode(configuredSecretBase64));
        wrongKey = Keys.hmacShaKeyFor(
                "wrong-signing-key-value-32-bytes!!".getBytes(StandardCharsets.UTF_8));

        testUsername = "jwt-test-" + UUID.randomUUID();

        User user = new User();
        user.setUsername(testUsername);
        user.setPassword(passwordEncoder.encode(TEST_PASSWORD));
        user.setName("JWT Test User");
        user.setAuthorities(Set.of(UserAuthorities.MODIFY_JOBS, UserAuthorities.LIST_USERS));
        testUser = userRepository.saveAndFlush(user);
    }

    /**
     * Removes the test user and its refresh tokens so the shared database is left clean and
     * rows from earlier runs can never leak into another test.
     */
    @AfterEach
    void tearDown() {
        if (testUser == null || testUser.getId() == null) {
            return;
        }
        Integer userId = testUser.getId();
        jdbcTemplate.update(
                "UPDATE refresh_tokens SET superseded_by_id = NULL, supersedes_id = NULL WHERE user_id = ?",
                userId);
        jdbcTemplate.update("DELETE FROM refresh_tokens WHERE user_id = ?", userId);
        jdbcTemplate.update("DELETE FROM user_authorities WHERE user_id = ?", userId);
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);
    }

    // --- Access token validation ---

    /**
     * A freshly issued access token authenticates against the test controller and carries the
     * user's username and authorities from the token claims.
     */
    @Test
    void validAccessTokenAuthenticatesAndExposesClaims() throws Exception {
        TokenPair tokens = login();

        me(tokens.accessToken())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(testUsername))
                .andExpect(jsonPath("$.authorities", hasItems("LIST_USERS", "MODIFY_JOBS")));
    }

    /**
     * An access token signed with a different secret must be rejected with 401 even when all
     * claims are otherwise valid, proving signature verification rejects incorrect keys.
     */
    @Test
    void accessTokenSignedWithWrongKeyIsRejected() throws Exception {
        Instant now = Instant.now();
        String forged = forgeAccessToken(
                wrongKey,
                testUsername,
                testUser.getId(),
                List.of("LIST_USERS"),
                now.minusSeconds(10),
                now.plusSeconds(300)
        );

        me(forged).andExpect(status().isUnauthorized());
    }

    /**
     * Modifying the signature of a legitimately issued access token must invalidate its
     * signature and cause a 401 rejection.
     */
    @Test
    void tamperedAccessTokenSignatureIsRejected() throws Exception {
        TokenPair tokens = login();
        String[] parts = tokens.accessToken().split("\\.");
        char last = parts[2].charAt(parts[2].length() - 1);
        char replacement = last == 'A' ? 'B' : 'A';
        String tampered = parts[0] + "." + parts[1] + "."
                + parts[2].substring(0, parts[2].length() - 1) + replacement;

        me(tampered).andExpect(status().isUnauthorized());
    }

    /**
     * An unsigned token using the "none" algorithm must never be accepted, as the server
     * only accepts signatures made with its configured key.
     */
    @Test
    void unsignedAlgNoneTokenIsRejected() throws Exception {
        Instant now = Instant.now();
        String header = base64Url("{\"alg\":\"none\",\"typ\":\"JWT\"}");
        String payload = base64Url("{"
                + "\"sub\":\"" + testUsername + "\","
                + "\"token_type\":\"access\","
                + "\"userId\":" + testUser.getId() + ","
                + "\"authorities\":[\"LIST_USERS\"],"
                + "\"iat\":" + now.getEpochSecond() + ","
                + "\"exp\":" + now.plusSeconds(300).getEpochSecond()
                + "}");
        String unsigned = header + "." + payload + ".";

        me(unsigned).andExpect(status().isUnauthorized());
    }

    /**
     * A completely malformed bearer value must be rejected with 401 rather than causing a
     * server error as the filter parses it.
     */
    @Test
    void malformedAccessTokenIsRejected() throws Exception {
        me("not-a-valid-jwt").andExpect(status().isUnauthorized());
    }

    /**
     * An access token whose expiration lies in the past must be rejected even though its
     * signature and claims are otherwise valid.
     */
    @Test
    void expiredAccessTokenIsRejected() throws Exception {
        Instant now = Instant.now();
        String expired = forgeAccessToken(
                configuredKey,
                testUsername,
                testUser.getId(),
                List.of("LIST_USERS"),
                now.minusSeconds(600),
                now.minusSeconds(60)
        );

        me(expired).andExpect(status().isUnauthorized());
    }

    /**
     * A valid refresh token presented as a bearer access token must be rejected because its
     * token type is not "access".
     */
    @Test
    void refreshTokenCannotBeUsedAsAccessToken() throws Exception {
        TokenPair tokens = login();

        me(tokens.refreshToken()).andExpect(status().isUnauthorized());
    }

    /**
     * A protected endpoint called without an Authorization header must be refused before any
     * controller logic runs.
     */
    @Test
    void missingAuthorizationHeaderIsRejected() throws Exception {
        mockMvc.perform(get("/api/jwt-test/me"))
                .andExpect(status().isForbidden());
    }

    /**
     * Tokens issued before a user-wide invalidation point (such as a logout or password
     * reset) are rejected on the next request even if their signature and expiry are valid.
     */
    @Test
    void accessTokenIssuedBeforeUserInvalidationIsRejected() throws Exception {
        Instant now = Instant.now();
        String olderToken = forgeAccessToken(
                configuredKey,
                testUsername,
                testUser.getId(),
                List.of("LIST_USERS"),
                now.minusSeconds(120),
                now.plusSeconds(300)
        );

        me(olderToken).andExpect(status().isOk());

        jwtService.invalidateTokensForUserId(testUser.getId());

        me(olderToken).andExpect(status().isUnauthorized());
    }

    // --- Login and token uniqueness ---

    /**
     * Two logins in immediate succession must produce distinct access and refresh tokens
     * (thanks to the unique token id) and both refresh tokens must remain usable.
     */
    @Test
    void consecutiveLoginsIssueUniqueUsableTokens() throws Exception {
        TokenPair first = login();
        TokenPair second = login();

        org.junit.jupiter.api.Assertions.assertNotEquals(first.accessToken(), second.accessToken());
        org.junit.jupiter.api.Assertions.assertNotEquals(first.refreshToken(), second.refreshToken());

        refreshOk(first.refreshToken());
        refreshOk(second.refreshToken());
    }

    // --- Refresh token validation ---

    /**
     * A refresh token signed with an incorrect key must be rejected with 401 by the refresh
     * endpoint before any stored token lookup can succeed.
     */
    @Test
    void refreshTokenSignedWithWrongKeyIsRejected() throws Exception {
        Instant now = Instant.now();
        String forged = forgeRefreshToken(
                wrongKey,
                testUsername,
                now.minusSeconds(10),
                now.plusSeconds(3600)
        );

        refreshExpectingUnauthorized(forged);
    }

    /**
     * A correctly signed refresh token that has no matching stored token must be rejected
     * as invalid credentials.
     */
    @Test
    void unknownSignedRefreshTokenIsRejected() throws Exception {
        Instant now = Instant.now();
        String unknown = forgeRefreshToken(
                configuredKey,
                testUsername,
                now.minusSeconds(10),
                now.plusSeconds(3600)
        );

        refreshExpectingUnauthorized(unknown);
    }

    /**
     * A refresh JWT whose expiration time has passed must be rejected with 401 rather than
     * rotated.
     */
    @Test
    void expiredRefreshTokenIsRejected() throws Exception {
        Instant now = Instant.now();
        String expired = forgeRefreshToken(
                configuredKey,
                testUsername,
                now.minusSeconds(7200),
                now.minusSeconds(60)
        );

        refreshExpectingUnauthorized(expired);
    }

    /**
     * Garbage content sent to the refresh endpoint must be mapped to a 401 invalid-credentials
     * response instead of surfacing as a 500.
     */
    @Test
    void malformedRefreshTokenIsRejectedWithUnauthorized() throws Exception {
        refreshExpectingUnauthorized("this-is-not-a-jwt");
    }

    /**
     * An access token must not be accepted by the refresh endpoint, which requires a token
     * whose type claim is "refresh".
     */
    @Test
    void accessTokenCannotBeUsedToRefresh() throws Exception {
        TokenPair tokens = login();

        refreshExpectingUnauthorized(tokens.accessToken());
    }

    // --- Refresh rotation chain ---

    /**
     * Refreshing with a valid token returns a new token pair, a new access token that works,
     * and a refresh token distinct from the one that was presented.
     */
    @Test
    void refreshRotatesTokensAndNewAccessTokenWorks() throws Exception {
        TokenPair first = login();

        TokenPair second = refreshOk(first.refreshToken());

        org.junit.jupiter.api.Assertions.assertNotEquals(first.accessToken(), second.accessToken());
        org.junit.jupiter.api.Assertions.assertNotEquals(first.refreshToken(), second.refreshToken());
        me(second.accessToken()).andExpect(status().isOk());
    }

    /**
     * Before acknowledgment, reusing the old refresh token (as if the response was lost)
     * deletes the unacknowledged successor, issues a fresh pair, and leaves the orphaned
     * successor rejected.
     */
    @Test
    void refreshBeforeAckDeletesUnacknowledgedSuccessorAndReissues() throws Exception {
        TokenPair initial = login();
        TokenPair orphanedSuccessor = refreshOk(initial.refreshToken());

        TokenPair reissued = refreshOk(initial.refreshToken());

        org.junit.jupiter.api.Assertions.assertNotEquals(
                orphanedSuccessor.refreshToken(), reissued.refreshToken());
        refreshExpectingUnauthorized(orphanedSuccessor.refreshToken());
        refreshOk(reissued.refreshToken());
    }

    /**
     * Acknowledging a rotated token expires the token it superseded, so the old token is
     * rejected while the acknowledged head of the chain stays usable.
     */
    @Test
    void acknowledgingRotatedTokenExpiresOldToken() throws Exception {
        TokenPair initial = login();
        TokenPair rotated = refreshOk(initial.refreshToken());

        ackOk(rotated.refreshToken());

        refreshExpectingUnauthorized(initial.refreshToken());
        refreshOk(rotated.refreshToken());
    }

    /**
     * When the chain has already rotated forward, replaying an older token is rejected and
     * does not disturb the current head of the chain.
     */
    @Test
    void replayingOldTokenAfterChainMovedOnIsRejected() throws Exception {
        TokenPair first = login();
        TokenPair second = refreshOk(first.refreshToken());
        ackOk(second.refreshToken());

        TokenPair third = refreshOk(second.refreshToken());
        ackOk(third.refreshToken());

        refreshExpectingUnauthorized(first.refreshToken());
        refreshExpectingUnauthorized(second.refreshToken());
        refreshOk(third.refreshToken());
    }

    /**
     * Using a successor token expires every unacknowledged ancestor in the chain, so older
     * tokens cannot be replayed even when no explicit acknowledgment was sent.
     */
    @Test
    void usingSuccessorExpiresUnacknowledgedAncestors() throws Exception {
        TokenPair first = login();
        TokenPair second = refreshOk(first.refreshToken());
        // No ack for `second`: rotating it must still expire `first`.
        TokenPair third = refreshOk(second.refreshToken());

        refreshExpectingUnauthorized(first.refreshToken());
        refreshOk(third.refreshToken());
    }

    /**
     * Sending the acknowledgment twice is harmless: both calls succeed, the predecessor stays
     * expired, and the head token remains valid.
     */
    @Test
    void acknowledgmentIsIdempotent() throws Exception {
        TokenPair first = login();
        TokenPair second = refreshOk(first.refreshToken());

        ackOk(second.refreshToken());
        ackOk(second.refreshToken());

        refreshExpectingUnauthorized(first.refreshToken());
        refreshOk(second.refreshToken());
    }

    /**
     * An acknowledgment for an unknown token is best-effort and ignored without error, and
     * must not affect the caller's existing session.
     */
    @Test
    void acknowledgingUnknownTokenIsIgnored() throws Exception {
        TokenPair tokens = login();

        ackOk("unknown-refresh-token");
        ackOk(jwtService.generateTokens(
                new otvosuzlet.javitasnyilntarto.model.MyUserDetails(testUser)).getRefreshToken());

        refreshOk(tokens.refreshToken());
    }

    // --- Logout chain revocation ---

    /**
     * Logging out with a superseded but still unacknowledged refresh token must revoke both
     * that token and its successor so neither can mint new sessions afterwards.
     */
    @Test
    void logoutWithOldUnacknowledgedTokenRevokesEntireChain() throws Exception {
        TokenPair initial = login();
        TokenPair rotated = refreshOk(initial.refreshToken());

        logoutOk(rotated.accessToken(), initial.refreshToken());

        refreshExpectingUnauthorized(initial.refreshToken());
        refreshExpectingUnauthorized(rotated.refreshToken());
    }

    /**
     * Logging out with the newest refresh token must also revoke the unacknowledged
     * predecessor it superseded.
     */
    @Test
    void logoutWithNewTokenRevokesPredecessor() throws Exception {
        TokenPair initial = login();
        TokenPair rotated = refreshOk(initial.refreshToken());

        logoutOk(rotated.accessToken(), rotated.refreshToken());

        refreshExpectingUnauthorized(rotated.refreshToken());
        refreshExpectingUnauthorized(initial.refreshToken());
    }

    // --- Active session invalidation ---

    /**
     * Invalidating the session used by the current login must reject its access token
     * immediately and revoke its refresh token.
     */
    @Test
    void invalidatingCurrentSessionRevokesAccessAndRefreshToken() throws Exception {
        TokenPair tokens = login();
        List<Integer> activeIds = activeTokenIds(tokens.accessToken());
        org.junit.jupiter.api.Assertions.assertEquals(1, activeIds.size());

        // Access-token invalidation allows a one-second clock-skew buffer.
        Thread.sleep(1100);
        invalidateTokenOk(tokens.accessToken(), activeIds.get(0));

        me(tokens.accessToken()).andExpect(status().isUnauthorized());
        refreshExpectingUnauthorized(tokens.refreshToken());
    }

    /**
     * Invalidating one token in a rotation chain must revoke every predecessor and successor
     * in that chain, not just the chosen row.
     */
    @Test
    void invalidatingActiveSessionRevokesWholeRotationChain() throws Exception {
        TokenPair initial = login();
        TokenPair rotated = refreshOk(initial.refreshToken());

        List<Integer> activeIds = activeTokenIds(rotated.accessToken());
        org.junit.jupiter.api.Assertions.assertEquals(2, activeIds.size());
        invalidateTokenOk(rotated.accessToken(), activeIds.get(0));

        refreshExpectingUnauthorized(initial.refreshToken());
        refreshExpectingUnauthorized(rotated.refreshToken());
    }

    // --- Helpers ---

    private record TokenPair(String accessToken, String refreshToken) {
    }

    private TokenPair login() throws Exception {
        LoginRequestDto loginRequest = new LoginRequestDto();
        loginRequest.setUsername(testUsername);
        loginRequest.setPassword(TEST_PASSWORD);

        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andReturn();

        return readTokens(result);
    }

    private TokenPair refreshOk(String refreshToken) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(refreshToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokens.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.tokens.refreshToken").isNotEmpty())
                .andReturn();

        return readTokens(result);
    }

    private void refreshExpectingUnauthorized(String refreshToken) throws Exception {
        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(refreshToken))
                .andExpect(status().isUnauthorized());
    }

    private void ackOk(String refreshToken) throws Exception {
        mockMvc.perform(post("/api/auth/refresh-ack")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(refreshToken))
                .andExpect(status().isOk());
    }

    private void logoutOk(String accessToken, String refreshToken) throws Exception {
        mockMvc.perform(post("/api/auth/logout")
                        .header("Authorization", "Bearer " + accessToken)
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(refreshToken))
                .andExpect(status().isOk());
    }

    private ResultActions me(String accessToken) throws Exception {
        return mockMvc.perform(get("/api/jwt-test/me")
                .header("Authorization", "Bearer " + accessToken));
    }

    private List<Integer> activeTokenIds(String accessToken) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/refresh-tokens/active")
                        .header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode tokens = objectMapper.readTree(result.getResponse().getContentAsString());
        List<Integer> ids = new ArrayList<>();
        tokens.forEach(token -> ids.add(token.get("id").asInt()));
        return ids;
    }

    private void invalidateTokenOk(String accessToken, int tokenId) throws Exception {
        mockMvc.perform(post("/api/refresh-tokens/" + tokenId + "/invalidate")
                        .header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isNoContent());
    }

    private TokenPair readTokens(MvcResult result) throws Exception {
        JsonNode tokens = objectMapper.readTree(result.getResponse().getContentAsString()).get("tokens");
        return new TokenPair(
                tokens.get("accessToken").asText(),
                tokens.get("refreshToken").asText()
        );
    }

    private String forgeAccessToken(
            SecretKey key,
            String username,
            Integer userId,
            List<String> authorities,
            Instant issuedAt,
            Instant expiresAt
    ) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("token_type", "access");
        claims.put("userId", userId);
        claims.put("authorities", authorities);

        return Jwts.builder()
                .claims(claims)
                .subject(username)
                .issuedAt(Date.from(issuedAt))
                .expiration(Date.from(expiresAt))
                .id(UUID.randomUUID().toString())
                .signWith(key)
                .compact();
    }

    private String forgeRefreshToken(
            SecretKey key,
            String username,
            Instant issuedAt,
            Instant expiresAt
    ) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("token_type", "refresh");

        return Jwts.builder()
                .claims(claims)
                .subject(username)
                .issuedAt(Date.from(issuedAt))
                .expiration(Date.from(expiresAt))
                .id(UUID.randomUUID().toString())
                .signWith(key)
                .compact();
    }

    private static String base64Url(String value) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
