package com.investmanager.api.auth.lifecycle;

import jakarta.validation.constraints.*;

public final class AccountRequests {
    private AccountRequests() {}
    public record Register(@NotBlank(message="Informe seu nome") @Size(max=100,message="Nome limitado a 100 caracteres") String name,
            @NotBlank(message="Informe seu e-mail") @Email(message="Informe um e-mail válido") @Size(max=150,message="E-mail muito longo") String email,
            @NotBlank(message="Informe sua senha") @Size(max=72,message="Senha muito longa") String password,
            @NotBlank(message="Confirme sua senha") @Size(max=72,message="Confirmação muito longa") String confirmation) {}
    public record EmailRequest(@NotBlank(message="Informe seu e-mail") @Email(message="Informe um e-mail válido") @Size(max=150,message="E-mail muito longo") String email) {}
    public record TokenRequest(@NotBlank(message="Link inválido") @Size(max=128,message="Link inválido") String token) {}
    public record Reset(@NotBlank(message="Link inválido") @Size(max=128,message="Link inválido") String token,
            @NotBlank(message="Informe sua senha") @Size(max=72,message="Senha muito longa") String password,
            @NotBlank(message="Confirme sua senha") @Size(max=72,message="Confirmação muito longa") String confirmation) {}
    public record Message(String message) {}
}
