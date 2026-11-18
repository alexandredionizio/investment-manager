package com.investmanager.api.auth.lifecycle;

import com.investmanager.api.auth.dto.LoginResponse;
import com.investmanager.api.auth.security.JwtService;
import com.investmanager.api.user.repository.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import java.net.URI;
import java.time.Instant;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/auth")
public class GoogleLoginController {
    public record PendingLogin(long userId,long version,Instant expiresAt) implements java.io.Serializable {}
    public static final String PENDING="IM_GOOGLE_LOGIN";
    private final UserRepository users;
    private final JwtService jwt;
    private final AuthRateLimiter limiter;
    private final String origin;
    private final boolean enabled;
    public GoogleLoginController(UserRepository users,JwtService jwt,AuthRateLimiter limiter,
            @Value("${investment.auth.frontend-url:http://localhost:5173}") String frontend,
            @Value("${investment.auth.google-enabled:false}") boolean enabled) {
        this.users=users;this.jwt=jwt;this.limiter=limiter;this.enabled=enabled;
        URI uri=URI.create(frontend); this.origin=uri.getScheme()+"://"+uri.getAuthority();
    }
    @GetMapping("/options") public Map<String,Boolean> options() { return Map.of("googleEnabled",enabled); }
    @PostMapping("/google/exchange")
    public LoginResponse exchange(HttpServletRequest request) {
        limiter.check("google-exchange",request.getRemoteAddr(),null);
        if (!enabled || !origin.equals(request.getHeader("Origin"))) throw new AccountException(403,"Origem de autenticação inválida.");
        var session=request.getSession(false);
        if (session==null) throw invalid();
        PendingLogin pending;
        synchronized(session) {
            Object value=session.getAttribute(PENDING);
            session.invalidate();
            if (!(value instanceof PendingLogin login) || !login.expiresAt().isAfter(Instant.now())) throw invalid();
            pending=login;
        }
        var user=users.findById(pending.userId()).orElseThrow(GoogleLoginController::invalid);
        if (!user.isEmailVerified() || user.getAuthVersion()!=pending.version()) throw invalid();
        return new LoginResponse(jwt.generateToken(user));
    }
    private static AccountException invalid() { return new AccountException(401,"A autenticação expirou. Inicie novamente o login com Google."); }
}
