package com.investmanager.api.b3import;

import com.investmanager.api.shared.exception.ErrorResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Limit input errors to these imports. Never return a parser exception or workbook content. */
@RestControllerAdvice(assignableTypes = {B3IncomePreviewController.class, B3ExpectedIncomePreviewController.class})
class B3IncomeInputHandler {
    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ErrorResponse> invalidInput() {
        return ResponseEntity.badRequest().body(new ErrorResponse(400, "Importação não concluída",
                "Confira a carteira selecionada, o formato da planilha B3 e os dados informados."));
    }
}
