package com.investmanager.api.auth.lifecycle;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Service;

@Service
public class AccountMailer {
    private final ObjectProvider<JavaMailSender> senders;
    private final String from;
    private final String frontend;
    public AccountMailer(ObjectProvider<JavaMailSender> senders,
            @Value("${investment.auth.mail-from:}") String from,
            @Value("${investment.auth.frontend-url:http://localhost:5173}") String frontend) {
        this.senders=senders; this.from=from; this.frontend=frontend.replaceAll("/+$", "");
    }
    public void requireAvailable() {
        try {
            var sender = senders.getIfAvailable();
            if (sender == null || from.isBlank()) throw unavailable();
            if (sender instanceof JavaMailSenderImpl smtp) smtp.testConnection();
        } catch (Exception failure) { throw unavailable(); }
    }
    public void sendLink(String email, String purpose, String token) {
        boolean verification = purpose.equals("VERIFY");
        String link = frontend + (verification ? "/confirm-email" : "/reset-password") + "#token=" + token;
        send(email, verification ? "Confirme seu e-mail — Investment Manager" : "Redefina sua senha — Investment Manager",
                (verification ? "Confirme seu e-mail em até 24 horas: " : "Redefina sua senha em até 30 minutos: ")
                + link + "\n\nEste link só pode ser utilizado uma vez. Se não solicitou, ignore esta mensagem.");
    }
    public void passwordChanged(String email) {
        send(email, "Senha alterada — Investment Manager",
                "Sua senha foi alterada e os acessos anteriores foram revogados. Se não foi você, solicite uma nova recuperação de senha.");
    }
    private void send(String email, String subject, String text) {
        try {
            var sender = senders.getIfAvailable();
            if (sender == null || from.isBlank()) throw unavailable();
            var message = new SimpleMailMessage();
            message.setFrom(from); message.setTo(email); message.setSubject(subject); message.setText(text);
            sender.send(message);
        } catch (RuntimeException failure) { throw unavailable(); }
    }
    private static AccountException unavailable() {
        return new AccountException(503, "O serviço de e-mail está indisponível. Tente novamente mais tarde.");
    }
}
