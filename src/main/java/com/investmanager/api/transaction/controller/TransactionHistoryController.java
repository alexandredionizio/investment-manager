package com.investmanager.api.transaction.controller;

import com.investmanager.api.transaction.service.TransactionHistoryService;
import com.investmanager.api.transaction.service.TransactionHistoryService.Filters;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/transactions/portfolio/{portfolioId}/history")
public class TransactionHistoryController {
    private final TransactionHistoryService history;

    public TransactionHistoryController(TransactionHistoryService history) {
        this.history = history;
    }

    @GetMapping
    public TransactionHistoryService.Page page(@PathVariable long portfolioId, Authentication authentication,
            @ModelAttribute Filters filters, @RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="20") int size) {
        return history.page(portfolioId, Long.parseLong(authentication.getName()), filters, page, size);
    }

    @GetMapping("/export")
    public List<TransactionHistoryService.Row> export(@PathVariable long portfolioId, Authentication authentication,
            @ModelAttribute Filters filters) {
        return history.export(portfolioId, Long.parseLong(authentication.getName()), filters);
    }
}
