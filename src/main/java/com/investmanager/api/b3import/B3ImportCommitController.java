package com.investmanager.api.b3import;

import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.util.List;

@RestController
@RequestMapping("/api/imports/b3")
public class B3ImportCommitController {
    private final B3ImportCommitService service;
    private final B3PendingService pending;
    private final B3ImportRejectionAuditService rejectionAudit;
    private final com.investmanager.api.transaction.service.B3TransactionReversalService reversals;

    public B3ImportCommitController(B3ImportCommitService service,
             com.investmanager.api.transaction.service.B3TransactionReversalService reversals,
             B3ImportRejectionAuditService rejectionAudit, B3PendingService pending) {
        this.pending = pending;
        this.service = service; this.reversals = reversals; this.rejectionAudit = rejectionAudit; }

    /** Consulta histórico restrito ao proprietário da carteira. */
    @GetMapping("/batches")
    public List<B3ImportBatchSummary> batches(@RequestParam("portfolioId") Long portfolioId,
                                               Authentication authentication) {
        return service.batches(portfolioId, Long.valueOf(authentication.getName()));
    }

    /** Somente o proprietário pode consultar tentativas explicitamente confirmadas e rejeitadas. */
    @GetMapping("/rejected-attempts")
    public List<B3ImportRejectionAuditService.RejectedAttempt> rejectedAttempts(
            @RequestParam Long portfolioId, Authentication authentication) {
        Long userId = Long.valueOf(authentication.getName());
        // Reutiliza a verificação de propriedade já existente no histórico.
        service.batches(portfolioId, userId);
        return rejectionAudit.find(portfolioId, userId);
    }

    /** Grava operações elegíveis e registra as pendentes no mesmo commit transacional. */
    @PostMapping(value = "/commit-partial", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public B3ImportCommitResponse commitPartial(@RequestParam("file") MultipartFile file,
                                                 @RequestParam("portfolioId") Long portfolioId,
                                                 @RequestParam("confirmed") boolean confirmed,
                                                 Authentication authentication) {
        return service.commitPartial(file, portfolioId, Long.valueOf(authentication.getName()), confirmed);
    }

    @PostMapping("/rejected-attempts/reconcile")
    public int reconcilePending(@RequestParam Long portfolioId, Authentication authentication) {
        return pending.synchronize(portfolioId, Long.valueOf(authentication.getName()));
    }

    @PostMapping(value = "/rejected-attempts/{id}/source", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public int restore(@PathVariable long id, @RequestParam Long portfolioId,
                       @RequestParam MultipartFile file, Authentication authentication) {
        return pending.restore(portfolioId, Long.valueOf(authentication.getName()), id, file);
    }

    @PostMapping("/rejected-attempts/{id}/register")
    public B3AutomaticRegistrationService.Result register(@PathVariable long id, @RequestParam Long portfolioId,
            @RequestParam int offset, @RequestBody B3PendingService.Selection selection, Authentication authentication) {
        return pending.register(portfolioId, Long.valueOf(authentication.getName()), id, selection, offset);
    }

    @PostMapping("/rejected-attempts/{id}/preview")
    public B3PendingService.Review preview(@PathVariable long id, @RequestParam Long portfolioId,
            @RequestBody B3PendingService.Selection selection, Authentication authentication) {
        return pending.preview(portfolioId, Long.valueOf(authentication.getName()), id, selection);
    }

    @PostMapping("/rejected-attempts/{id}/commit")
    public B3ImportCommitResponse recover(@PathVariable long id, @RequestParam Long portfolioId,
            @RequestBody B3PendingService.Selection selection, Authentication authentication) {
        return service.recover(portfolioId, Long.valueOf(authentication.getName()), id, selection);
    }

    public record ResolveRequest(String note, boolean confirmed) {}

    @PostMapping("/rejected-attempts/{attemptId}/rows/{excelRow}/resolve")
    public void resolveRejectedRow(@PathVariable long attemptId, @PathVariable int excelRow,
                                   @RequestParam Long portfolioId, @RequestBody ResolveRequest request,
                                   Authentication authentication) {
        Long userId = Long.valueOf(authentication.getName());
        service.batches(portfolioId, userId);
        if (request == null || !request.confirmed())
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "Confirme expressamente a resolução da linha.");
        pending.resolveOne(portfolioId, userId, attemptId, excelRow, request.note());
    }

    @PostMapping("/rejected-attempts/{attemptId}/resolve")
    public void resolveRejected(@PathVariable long attemptId, @RequestParam Long portfolioId,
                                @RequestBody ResolveRequest request, Authentication authentication) {
        Long userId = Long.valueOf(authentication.getName());
        service.batches(portfolioId, userId); // existing owner check
        if (request == null || !request.confirmed())
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "Confirme expressamente o encerramento da pendência.");
        rejectionAudit.resolve(attemptId, portfolioId, userId, request.note());
    }

    public record ReversalRequest(String reason, boolean confirmed) {}

    @GetMapping("/linked-transactions")
    public List<Long> linkedTransactions(@RequestParam Long portfolioId, Authentication authentication) {
        return reversals.importedTransactionIds(portfolioId, Long.valueOf(authentication.getName()));
    }

    @GetMapping("/reversals")
    public List<com.investmanager.api.transaction.service.B3TransactionReversalService.Reversal> reversals(
            @RequestParam Long portfolioId, Authentication authentication) {
        return reversals.reversals(portfolioId, Long.valueOf(authentication.getName()));
    }

    @PostMapping("/reversals/{transactionId}")
    public com.investmanager.api.transaction.service.B3TransactionReversalService.Reversal reverse(
            @PathVariable Long transactionId, @RequestBody ReversalRequest request, Authentication authentication) {
        return reversals.reverse(transactionId, Long.valueOf(authentication.getName()),
                request.reason(), request.confirmed());
    }

    /** A gravação requer consentimento explícito e revalida o lote dentro de uma única transação. */
    @PostMapping(value = "/commit", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public B3ImportCommitResponse commit(@RequestParam("file") MultipartFile file,
                                         @RequestParam("portfolioId") Long portfolioId,
                                         @RequestParam("confirmed") boolean confirmed,
                                         Authentication authentication) {
        return service.commit(file, portfolioId, Long.valueOf(authentication.getName()), confirmed);
    }
}
