package com.investmanager.api.auth.lifecycle;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
import static com.investmanager.api.auth.lifecycle.AccountRequests.*;

@RestController
@RequestMapping("/api/v1/auth")
public class AccountController {
    private final AccountService accounts;
    private final AuthRateLimiter limiter;
    public AccountController(AccountService accounts,AuthRateLimiter limiter) { this.accounts=accounts; this.limiter=limiter; }
    @PostMapping("/register")
    public Message register(@Valid @RequestBody Register body,HttpServletRequest request) {
        limiter.check("register",request.getRemoteAddr(),body.email());
        return new Message(accounts.register(body));
    }
    @PostMapping("/resend-confirmation")
    public Message resend(@Valid @RequestBody EmailRequest body,HttpServletRequest request) {
        limiter.check("verify-request",request.getRemoteAddr(),body.email());
        return new Message(accounts.requestLink(body.email(),"VERIFY"));
    }
    @PostMapping("/forgot-password")
    public Message forgot(@Valid @RequestBody EmailRequest body,HttpServletRequest request) {
        limiter.check("reset-request",request.getRemoteAddr(),body.email());
        return new Message(accounts.requestLink(body.email(),"RESET"));
    }
    @PostMapping("/confirm-email")
    public Message confirm(@Valid @RequestBody TokenRequest body,HttpServletRequest request) {
        limiter.check("verify",request.getRemoteAddr(),null);
        return new Message(accounts.verify(body.token()));
    }
    @PostMapping("/reset-password")
    public Message reset(@Valid @RequestBody Reset body,HttpServletRequest request) {
        limiter.check("reset",request.getRemoteAddr(),null);
        return new Message(accounts.reset(body));
    }
}
