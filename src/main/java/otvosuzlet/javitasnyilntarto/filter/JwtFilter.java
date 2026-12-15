package otvosuzlet.javitasnyilntarto.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import io.jsonwebtoken.JwtException;
import otvosuzlet.javitasnyilntarto.service.JWTService;

import java.io.IOException;

@Component
public class JwtFilter extends OncePerRequestFilter {
    @Autowired
    private JWTService jwtService;
    @Autowired
    ApplicationContext context;

    /**
     * Skips JWT processing for the error endpoint and the login and token-refresh paths,
     * which must remain reachable without an access token.
     *
     * @param request the incoming request
     * @return {@code true} when the request should bypass this filter
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String servletPath = request.getServletPath();
        return servletPath != null && (
            "/api/error".equals(servletPath)
            || servletPath.startsWith("/api/auth/login")
            || servletPath.startsWith("/api/auth/refresh-v2")
            || servletPath.startsWith("/api/auth/refresh-ack")
            );
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain) throws ServletException, IOException {
        String authHeader = request.getHeader("Authorization");
        String jwtToken = null;
        String username = null;
        try {
            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                jwtToken = authHeader.substring(7);
                username = jwtService.extractUserName(jwtToken);
            }
            if(username != null && SecurityContextHolder.getContext().getAuthentication() == null) {
                if(jwtService.validateToken(jwtToken)) {
                    var authorities = jwtService.extractAuthorities(jwtToken);
                    User principal = new User(username, "", authorities);
                    
                    UsernamePasswordAuthenticationToken token = new UsernamePasswordAuthenticationToken(
                        principal, null, authorities);
                    
                    token.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                    SecurityContextHolder.getContext().setAuthentication(token);
                }
                else{
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    return;
                }
            }
        } catch (JwtException e) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        filterChain.doFilter(request, response);
    }
}
