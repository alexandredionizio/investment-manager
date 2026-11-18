package com.investmanager.api.user.controller;

import com.investmanager.api.user.dto.UserCreateRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/users")
@Tag(
        name = "Users",
        description = "Endpoints for user management"
)
public class UserController {

    private final com.investmanager.api.auth.lifecycle.AccountService accounts;
    private final com.investmanager.api.auth.lifecycle.AuthRateLimiter limiter;

    public UserController(com.investmanager.api.auth.lifecycle.AccountService accounts, com.investmanager.api.auth.lifecycle.AuthRateLimiter limiter) {
        this.accounts=accounts; this.limiter=limiter;
    }

    @Operation(
            summary = "Create user",
            description = "Starts email registration; activation is required before password login"
    )
    @ApiResponses({
            @ApiResponse(
                    responseCode = "202",
                    description = "Registration request accepted with a generic response"
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "Invalid request data"
            ),
            @ApiResponse(
                    responseCode = "503",
                    description = "Email delivery unavailable"
            )
    })
    @PostMapping
    public ResponseEntity<com.investmanager.api.auth.lifecycle.AccountRequests.Message> create(
            @RequestBody @Valid UserCreateRequest request, jakarta.servlet.http.HttpServletRequest servletRequest) {

        limiter.check("register",servletRequest.getRemoteAddr(),request.email());
        String message=accounts.register(new com.investmanager.api.auth.lifecycle.AccountRequests.Register(
                request.name(),request.email(),request.password(),request.password()));

        return ResponseEntity
                .status(HttpStatus.ACCEPTED)
                .body(new com.investmanager.api.auth.lifecycle.AccountRequests.Message(message));
    }
}
