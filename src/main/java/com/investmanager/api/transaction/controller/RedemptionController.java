package com.investmanager.api.transaction.controller;

import com.investmanager.api.shared.exception.ErrorResponse;
import com.investmanager.api.transaction.dto.TransactionResponse;
import com.investmanager.api.transaction.service.RedemptionService;
import jakarta.validation.Valid;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/transactions/redemptions")
public class RedemptionController {
    private final RedemptionService service;

    public RedemptionController(RedemptionService service) {
        this.service = service;
    }

    @PostMapping("/preview")
    public RedemptionService.Preview preview(@RequestBody @Valid RedemptionService.Request request, Authentication auth) {
        return service.preview(request, Long.valueOf(auth.getName()));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TransactionResponse confirm(@RequestBody @Valid RedemptionService.Request request, Authentication auth) {
        return service.confirm(request, Long.valueOf(auth.getName()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ErrorResponse> invalid(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(
                new ErrorResponse(e.getStatusCode().value(), "Resgate indisponível", e.getReason()));
    }
}
