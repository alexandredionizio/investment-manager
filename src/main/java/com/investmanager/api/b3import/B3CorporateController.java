package com.investmanager.api.b3import;

import com.investmanager.api.shared.exception.ErrorResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import java.util.List;

@RestController
@RequestMapping("/api/v1/portfolios/{portfolio}/corporate-events")
public class B3CorporateController {
    private final B3CorporateService service;
    private final ObjectMapper json;

    public B3CorporateController(B3CorporateService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    private CorporateEffect.Review parse(String input) {
        try { return json.readValue(input,CorporateEffect.Review.class); }
        catch (RuntimeException ex) { throw new IllegalArgumentException("Confira datas, tipo e valores da revisão."); }
    }

    @PostMapping("/preview")
    public B3CorporateService.Preview preview(@PathVariable long portfolio, @RequestParam MultipartFile file,
            @RequestParam(required = false) String review, Authentication auth) {
        return service.preview(portfolio,Long.parseLong(auth.getName()),file,review == null ? null : parse(review));
    }

    @PostMapping("/confirm")
    public void confirm(@PathVariable long portfolio, @RequestParam MultipartFile file, @RequestParam String review,
                        @RequestParam String token, @RequestParam boolean confirmed, Authentication auth) {
        service.confirm(portfolio,Long.parseLong(auth.getName()),file,parse(review),token,confirmed);
    }

    @GetMapping
    public List<B3CorporateService.Audit> audit(@PathVariable long portfolio, Authentication auth) {
        return service.audit(portfolio,Long.parseLong(auth.getName()));
    }

    record Reversal(String reason, boolean confirmed) {}
    @PostMapping("/{event}/reverse")
    public void reverse(@PathVariable long portfolio, @PathVariable long event, @RequestBody Reversal request, Authentication auth) {
        service.reverse(portfolio,Long.parseLong(auth.getName()),event,request.reason(),request.confirmed());
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ErrorResponse> conflict(ResponseStatusException ex) {
        return ResponseEntity.status(ex.getStatusCode()).body(new ErrorResponse(ex.getStatusCode().value(),
                "Evento não aplicado",ex.getReason()));
    }
}
