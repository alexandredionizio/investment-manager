package com.investmanager.api.b3import;

import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/imports/b3")
public class B3AutomaticRegistrationController {
    private final B3AutomaticRegistrationService registration;

    public B3AutomaticRegistrationController(B3AutomaticRegistrationService registration) {
        this.registration = registration;
    }

    /** Cadastra somente ativos com identidade B3 confirmada e corretoras com nome exato do arquivo. */
    @PostMapping(value = "/auto-register", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public B3AutomaticRegistrationService.Result register(@RequestParam("file") MultipartFile file,
                                                            @RequestParam("portfolioId") Long portfolioId,
                                                            @RequestParam(value = "offset", defaultValue = "0") int offset,
                                                            Authentication authentication) {
        return registration.prepare(file, portfolioId, Long.valueOf(authentication.getName()), offset);
    }
}
