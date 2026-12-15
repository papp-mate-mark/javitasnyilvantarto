package otvosuzlet.javitasnyilntarto.service;

import io.jsonwebtoken.JwtException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.convert.ConversionService;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import otvosuzlet.javitasnyilntarto.dto.LoginRequestDto;
import otvosuzlet.javitasnyilntarto.dto.LoginResponse;
import otvosuzlet.javitasnyilntarto.dto.PageResponse;
import otvosuzlet.javitasnyilntarto.dto.RegisterUserRequest;
import otvosuzlet.javitasnyilntarto.dto.ResetOwnPasswordRequest;
import otvosuzlet.javitasnyilntarto.dto.ResetPasswordResponse;
import otvosuzlet.javitasnyilntarto.dto.TokensResponseDTO;
import otvosuzlet.javitasnyilntarto.dto.UserSearchRequest;
import otvosuzlet.javitasnyilntarto.enums.UserAuthorities;
import otvosuzlet.javitasnyilntarto.exceptions.InvalidCredentialsException;
import otvosuzlet.javitasnyilntarto.exceptions.UserNotFoundException;
import otvosuzlet.javitasnyilntarto.exceptions.UseranemeNotUniqueException;
import otvosuzlet.javitasnyilntarto.exceptions.ValidationException;
import otvosuzlet.javitasnyilntarto.model.RefreshToken;
import otvosuzlet.javitasnyilntarto.model.User;
import otvosuzlet.javitasnyilntarto.model.UserDto;
import otvosuzlet.javitasnyilntarto.model.MyUserDetails;
import otvosuzlet.javitasnyilntarto.repository.RefreshTokenRepository;
import otvosuzlet.javitasnyilntarto.repository.UserRepository;
import otvosuzlet.javitasnyilntarto.specification.UserSearchSpec;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;

@Service
public class UserServiceImpl implements UserService{
    
    @Autowired
    private JWTService jwtService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private ConversionService conversionService;

    BCryptPasswordEncoder bCryptPasswordEncoder = new BCryptPasswordEncoder(12);

    @Autowired
    AuthenticationManager authManager;
    
    private static final int PASS_LENGTH = 20;

    private static final Logger logger = LoggerFactory.getLogger("fileLogger");


    /** {@inheritDoc} */
    @Override
    @Transactional
    public ResetPasswordResponse registerUser(RegisterUserRequest request){
        try{
            User user = assingValuesToUser(request, new User());
            String generatedPassword = generateStrongPassword(PASS_LENGTH);
            user.setPassword(bCryptPasswordEncoder.encode(generatedPassword));
            userRepository.save(user);

            return new ResetPasswordResponse(generatedPassword);
        
        }catch(UseranemeNotUniqueException e){
            throw new ValidationException("username", "validation.username.already.exists");
        }
    }

    /** {@inheritDoc} */
    @Override
    @Transactional
    public void updateUser(Integer id, RegisterUserRequest request) {
        User user = findUserById(id);
        try{
            userRepository.save(assingValuesToUser(request, user));
            jwtService.invalidateTokensForUserId(id);
        }catch(UseranemeNotUniqueException e){
            throw new ValidationException("username", "validation.username.already.exists");
        }
    }

    private User assingValuesToUser(RegisterUserRequest request, User user) {
        boolean usernameChanged = user.getId() == null || !request.getUsername().equals(user.getUsername());
        if (usernameChanged && userRepository.existsByUsername(request.getUsername())) {
            throw new UseranemeNotUniqueException("A felhasználónév már foglalt");
        }

        if(request.getName() == null || request.getName().isBlank()){
            user.setName(null);
        }
        else{
            user.setName(request.getName());
        }
        
        user.setUsername(request.getUsername());
        user.setAuthorities(request.getAuthorities());
        return user;
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public User findUserById(Integer id) {
        return userRepository.findById(id).orElseThrow(()->new UserNotFoundException("Nincs ilyen felhasználó"));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public PageResponse<UserDto> searchUsers(UserSearchRequest search, Pageable pageable) {
        Page<UserDto> page = userRepository.findAll(UserSearchSpec.withFilters(search), pageable)
            .map(user -> conversionService.convert(user, UserDto.class));

        @SuppressWarnings("unchecked")
        PageResponse<UserDto> response = conversionService.convert(page, PageResponse.class);
        return response;
    }

    /** {@inheritDoc} */
    @Override
    @Transactional
    public void createAdminIfNotExists() {
        if (userRepository.count() > 0) {
            return;
        }
        
        User root = new User();
        root.setAuthorities(Set.copyOf(Arrays.asList(UserAuthorities.values())));
        String rootPass = generateStrongPassword(PASS_LENGTH);
        System.out.println("----------------------");
        System.out.println("\tRoot pass: "+rootPass);
        System.out.println("----------------------");

        root.setPassword(bCryptPasswordEncoder.encode(rootPass));
        root.setUsername("root");
        userRepository.save(root);
    }
    /** {@inheritDoc} */
    @Override
    @Transactional
    public void deleteUser(Integer id) {
        User userToDelete = userRepository.findById(id)
                .orElseThrow(() -> new UserNotFoundException("Nem található felhasználó a törléshez: " + id));
        jwtService.invalidateTokensForUserId(id);
        userRepository.delete(userToDelete);
    }

    /** {@inheritDoc} */
    @Override
    @Transactional
    public ResetPasswordResponse resetPassword(Integer id) {
        User user = userRepository.findById(id)
                .orElseThrow(() -> new UserNotFoundException("Nem található felhasználó: " + id));

        String newPassword = generateStrongPassword(PASS_LENGTH);
        user.setPassword(bCryptPasswordEncoder.encode(newPassword));
        userRepository.save(user);

        jwtService.invalidateTokensForUserId(id);

        return new ResetPasswordResponse(newPassword);
    }

    /** {@inheritDoc} */
    @Override
    @Transactional
    public void resetOwnPassword(String username, ResetOwnPasswordRequest request) {
        User user = findByUsername(username);

        invalidateOtherRefreshTokensByUser(request.getRefreshToken(), user);

        user.setPassword(bCryptPasswordEncoder.encode(request.getNewPassword()));
        userRepository.save(user);

        jwtService.invalidateTokensForUserId(user.getId());
    }

    private String generateStrongPassword(int length) {
        // Ensure a mix of categories and avoid ambiguous chars if you prefer.
        final String upper = "ABCDEFGHJKLMNPQRSTUVWXYZ";
        final String lower = "abcdefghijkmnpqrstuvwxyz";
        final String digits = "23456789";
        final String all = upper + lower + digits;

        SecureRandom rng = new SecureRandom();

        StringBuilder sb = new StringBuilder(length);
        sb.append(upper.charAt(rng.nextInt(upper.length())));
        sb.append(lower.charAt(rng.nextInt(lower.length())));
        sb.append(digits.charAt(rng.nextInt(digits.length())));

        for (int i = sb.length(); i < length; i++) {
            sb.append(all.charAt(rng.nextInt(all.length())));
        }

        // Shuffle
        char[] chars = sb.toString().toCharArray();
        for (int i = chars.length - 1; i > 0; i--) {
            int j = rng.nextInt(i + 1);
            char tmp = chars[i];
            chars[i] = chars[j];
            chars[j] = tmp;
        }
        return new String(chars);
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public User findByUsername(String username) {
        return userRepository.findByUsername(username)
            .orElseThrow(() -> new UserNotFoundException("Nincs ilyen felhasználó"));
    }


    /** {@inheritDoc} */
    @Override
    @Transactional
    public LoginResponse verify(LoginRequestDto user, String ipAddress, String userAgent) {
        try {
            Authentication authentication = authManager.authenticate(
                new UsernamePasswordAuthenticationToken(user.getUsername(), user.getPassword()));

            if (!authentication.isAuthenticated()) {
                throw new InvalidCredentialsException("Hibás felhasználónév vagy jelszó");
            }

            User persistedUser = findByUsername(user.getUsername());
            TokensResponseDTO tokens = jwtService.generateTokens(new MyUserDetails(persistedUser));
            saveRefreshToken(tokens.getRefreshToken(), persistedUser, ipAddress, userAgent);

            LoginResponse loginResponse = new LoginResponse();
            loginResponse.setTokens(tokens);
            loginResponse.setName(persistedUser.getName());
            return loginResponse;
        } catch (AuthenticationException e) {
            throw new InvalidCredentialsException("Hibás felhasználónév vagy jelszó");
        }
    }

    /**
     * Graceful refresh with token chaining: the old token is NOT invalidated when a new pair
     * is issued. Instead the old token points at its successor (supersededBy), and the
     * successor points back (supersedes). The client acknowledges receipt via
     * {@link #acknowledgeRefresh(String)}, which expires the old token. Until then the old
     * token stays usable: a retry with it (lost response) deletes the unacknowledged successor
     * and issues a fresh pair, so at most one successor is ever alive and no rogue tokens can
     * accumulate. Presenting a token whose successor was already acknowledged/expired is a
     * genuine rejection (401).
     *
     * @param refreshToken the refresh token presented by the client
     * @param ipAddress the IP address to record on the replacement token
     * @param userAgent the user agent to record on the replacement token
     * @return a login response containing the new token pair and the user's display name
     * @throws InvalidCredentialsException if the token is malformed, expired, revoked or not a refresh token
     */
    @Override
    @Transactional
    public LoginResponse refreshV2(String refreshToken, String ipAddress, String userAgent) {
        String tokenType;
        try {
            tokenType = jwtService.extractTokenType(refreshToken);
        } catch (JwtException e) {
            // Malformed/garbage token: a genuine rejection, not a server failure
            throw new InvalidCredentialsException("Invalid refresh token");
        }

        if (!"refresh".equals(tokenType)) {
            throw new InvalidCredentialsException("Invalid token type");
        }

        if (jwtService.isTokenExpired(refreshToken)) {
            throw new InvalidCredentialsException("Refresh token expired");
        }
        RefreshToken token = findTokenByRefreshToken(refreshToken);

        if (isDead(token)) {
            throw new InvalidCredentialsException("Refresh token has been revoked");
        }

        RefreshToken successor = token.getSupersededBy();
        if (successor != null) {
            if (isDead(successor) || successor.getSupersededBy() != null) {
                // The successor was acknowledged (expired) or the chain already moved on:
                // this token is an old replay, not a client that lost a response.
                throw new InvalidCredentialsException("Refresh token has been revoked");
            }
            // Lost acknowledgment: the client never received `successor`. Delete it so no
            // rogue token survives, then rotate forward from this token as usual.
            token.setSupersededBy(null);
            refreshTokenRepository.flush(); // null the FK before deleting the orphan
            refreshTokenRepository.delete(successor);
            // Flush the delete before the replacement is added to the user's token collection;
            // otherwise the pending delete can be swallowed by the owning collection's cascade.
            refreshTokenRepository.flush();
        }

        // Using this token proves the client received it, so every unacknowledged
        // predecessor in the chain is confirmed dead — expire them all.
        expirePredecessors(token);

        // Rotate: chain this token to its replacement and issue a fresh pair.
        String username = jwtService.extractUserName(refreshToken);

        User persistedUser = findByUsername(username);
        TokensResponseDTO tokens = jwtService.generateTokens(new MyUserDetails(persistedUser));
        RefreshToken replacement = saveRefreshToken(tokens.getRefreshToken(), persistedUser, ipAddress, userAgent);
        token.setSupersededBy(replacement);
        replacement.setSupersedes(token);

        LoginResponse loginResponse = new LoginResponse();
        loginResponse.setTokens(tokens);
        loginResponse.setName(persistedUser.getName());
        return loginResponse;
    }

    /**
     * Acknowledges receipt of a rotated refresh token: expires the token it superseded,
     * closing the reuse window. Best-effort and idempotent — unknown tokens are ignored
     * (e.g. an orphan already deleted by {@link #refreshV2(String, String, String)}).
     *
     * @param refreshToken the newly issued refresh token being acknowledged
     */
    @Override
    @Transactional
    public void acknowledgeRefresh(String refreshToken) {
        try {
            RefreshToken token = findTokenByRefreshToken(refreshToken);
            RefreshToken previous = token.getSupersedes();
            if (previous != null && !isDead(previous)) {
                previous.setExpiresAt(Instant.now());
                refreshTokenRepository.save(previous);
            }
        } catch (InvalidCredentialsException e) {
            logger.warn("Refresh acknowledgment for unknown token ignored: {}", e.getMessage());
        }
    }

    /** True if the token was revoked or its (possibly shortened) expiry date passed. */
    private boolean isDead(RefreshToken token) {
        Instant expiresAt = token.getExpiresAt();
        return token.getRevokedAt() != null
                || expiresAt != null && expiresAt.isBefore(Instant.now());
    }

    /** Expires every not-yet-dead predecessor in this token's chain. */
    private void expirePredecessors(RefreshToken token) {
        RefreshToken current = token.getSupersedes();
        while (current != null) {
            if (!isDead(current)) {
                current.setExpiresAt(Instant.now());
                refreshTokenRepository.save(current);
            }
            current = current.getSupersedes();
        }
    }
    private String sha256Base64Url(String token) {
        if (token == null) {
            throw new IllegalArgumentException("token must not be null");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
    private RefreshToken saveRefreshToken(String token, User user, String ipAddress, String userAgent) {
        RefreshToken refreshToken = new RefreshToken();
        refreshToken.setTokenHash(sha256Base64Url(token));
        refreshToken.setUser(user);
        refreshToken.setRevokedAt(null);
        refreshToken.setIpAddress(ipAddress);
        refreshToken.setUserAgent(userAgent);
        Instant expiresAt = jwtService.extractExpiration(token).toInstant();
        refreshToken.setExpiresAt(expiresAt);

        refreshTokenRepository.save(refreshToken);

        user.getRefreshTokens().add(refreshToken);
        return refreshToken;
    }
    
    public RefreshToken invalidateRefreshToken(RefreshToken token){
        if(token.getRevokedAt() == null || token.getRevokedAt().isAfter(Instant.now())){
            token.setRevokedAt(Instant.now());
        }
        refreshTokenRepository.save(token);
        return token;
    }
    /** {@inheritDoc} */
    @Override
    @Transactional
    public RefreshToken invalidateRefreshTokenString(String token){
        RefreshToken refreshToken = findTokenByRefreshToken(token);
        jwtService.invalidateTokensForUserId(refreshToken.getUser().getId());
        revokeChain(refreshToken);
        return refreshToken;
    }

    /**
     * Revokes the given token together with every predecessor and successor in its
     * chain. With chained rotation a logout via an old (superseded but unacknowledged)
     * token would otherwise leave the successor redeemable, and vice versa — a rogue
     * token that could mint fresh login instances.
     */
    private void revokeChain(RefreshToken token) {
        RefreshToken predecessor = token.getSupersedes();
        while (predecessor != null) {
            invalidateRefreshToken(predecessor);
            predecessor = predecessor.getSupersedes();
        }
        RefreshToken successor = token.getSupersededBy();
        while (successor != null) {
            invalidateRefreshToken(successor);
            successor = successor.getSupersededBy();
        }
        invalidateRefreshToken(token);
    }

    /** {@inheritDoc} */
    @Override
    @Transactional
    public void invalidateOtherRefreshTokensByUsername(String token, String authenticatedUsername) {
        User user = findByUsername(authenticatedUsername);
        invalidateOtherRefreshTokensByUser(token, user);
        jwtService.invalidateTokensForUserId(user.getId());
    }

    @Transactional
    private void invalidateOtherRefreshTokensByUser(String token, User user) {
        String tokenHash = sha256Base64Url(token);

        user.getRefreshTokens().stream()
            .filter(t -> !t.getTokenHash().equals(tokenHash))
            .forEach(this::invalidateRefreshToken);
    }

    private RefreshToken findTokenByRefreshToken(String token){
        String tokenHash = sha256Base64Url(token);
        return refreshTokenRepository.findByTokenHash(tokenHash).orElseThrow(() -> new InvalidCredentialsException("Refresh token not found"));
    }
}
