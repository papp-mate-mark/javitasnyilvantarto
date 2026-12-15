package otvosuzlet.javitasnyilntarto.controllers;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import otvosuzlet.javitasnyilntarto.dto.LoginRequestDto;
import otvosuzlet.javitasnyilntarto.dto.LoginResponse;
import otvosuzlet.javitasnyilntarto.service.UserService;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    
    @Autowired
    private UserService service;
    
    /**
     * Authenticates a user and generates access and refresh tokens.
     *
     * @param user The login request containing user credentials.
     * @param request The HTTP request to extract IP and user agent.
     * @return The login response consisting of the generated tokens and user authorities.
     */
    @PostMapping("/login")
    public LoginResponse login(@RequestBody LoginRequestDto user, HttpServletRequest request) {
        String ipAddress = getClientIpAddress(request);
        String userAgent = request.getHeader("User-Agent");
        return service.verify(user, ipAddress, userAgent);
    }

    /**
     * Returns a new token pair using a refresh token.
     *
     * The old token is NOT invalidated: it is chained to its successor (superseded_by) so a
     * client that lost the previous response can retry with the old token — the
     * unacknowledged successor is deleted and a fresh pair is issued, instead of logging the
     * client out. The client then acknowledges the new token via {@link #refreshAck}, which
     * expires the old one. Presenting an already acknowledged/expired token is rejected with 401.
     *
     * Deliberately has no catch-all: genuine rejections (InvalidCredentialsException) are
     * mapped to 401 by the GlobalExceptionHandler; anything else fails as 500 so a sick
     * server cannot log clients out.
     *
     * @param refreshToken The raw refresh token string provided by the user.
     * @param request The HTTP request to extract IP and user agent.
     * @return The updated login response containing new tokens.
     * @throws otvosuzlet.javitasnyilntarto.exceptions.InvalidCredentialsException if the token is invalid, expired or already acknowledged.
     */
    @PostMapping("/refresh-v2")
    public LoginResponse refreshV2(@RequestBody String refreshToken, HttpServletRequest request) {
        String ipAddress = getClientIpAddress(request);
        String userAgent = request.getHeader("User-Agent");
        return service.refreshV2(refreshToken, ipAddress, userAgent);
    }

    /**
     * Acknowledges receipt of a rotated refresh token (the token the client received
     * from {@link #refreshV2}). Expires the token it superseded, closing the reuse
     * window. Best-effort and idempotent: unknown tokens are ignored.
     *
     * @param refreshToken The raw (new) refresh token the client just received.
     */
    @PostMapping("/refresh-ack")
    public void refreshAck(@RequestBody String refreshToken) {
        service.acknowledgeRefresh(refreshToken);
    }
    
    /**
     * Logs out the user by terminating the provided refresh token.
     *
     * @param refreshToken The refresh token corresponding to the session to invalidate.
     */
    @PostMapping("/logout")
    public void logout(@RequestBody String refreshToken) {
        this.service.invalidateRefreshTokenString(refreshToken);
    }

    /**
     * Invalidates all other refresh tokens for the same user, keeping only the provided token valid.
     * Effectively logs out from all other sessions/devices.
     * Only invalidates tokens for the authenticated user.
     *
     * @param refreshToken The refresh token to keep valid.
     */
    @PostMapping("/logout-others")
    public void logoutOthers(@RequestBody String refreshToken) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        String username = authentication.getName();
        this.service.invalidateOtherRefreshTokensByUsername(refreshToken, username);
    }

    private String getClientIpAddress(HttpServletRequest request) {
        String xForwardedFor = request.getHeader("X-Forwarded-For");
        if (xForwardedFor != null && !xForwardedFor.isEmpty()) {
            return xForwardedFor.split(",")[0].trim();
        }
        String xRealIp = request.getHeader("X-Real-IP");
        if (xRealIp != null && !xRealIp.isEmpty()) {
            return xRealIp;
        }
        return request.getRemoteAddr();
    }
}
