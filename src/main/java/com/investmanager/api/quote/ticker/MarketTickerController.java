package com.investmanager.api.quote.ticker;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/market/ticker")
public class MarketTickerController {
    private final MarketTickerService service;
    public MarketTickerController(MarketTickerService service) { this.service = service; }
    @GetMapping public MarketTickerResponse getTicker() { return service.getTicker(); }
}
