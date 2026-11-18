package com.investmanager.api.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

public record LoginRequest(

        @NotBlank(message = "O e-mail é obrigatório")
        @Email(message = "O e-mail deve possuir um formato válido")
        @jakarta.validation.constraints.Size(max=150, message="O e-mail deve possuir no máximo 150 caracteres")
        String email,

        @NotBlank(message = "A senha é obrigatória")
        @jakarta.validation.constraints.Size(max=72, message="Senha muito longa")
        String password
) {
}
