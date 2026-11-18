package com.investmanager.api.auth.lifecycle;

import com.investmanager.api.user.entity.User;
import com.investmanager.api.user.repository.UserRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

@Service
public class AccountService {
    public static final String REQUESTED = "Se a conta for elegível, você receberá um e-mail com as instruções. Confira também a pasta de spam.";
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final JdbcTemplate jdbc;
    private final AccountMailer mailer;
    private final TransactionTemplate tx;
    public AccountService(UserRepository users, PasswordEncoder encoder, JdbcTemplate jdbc,
            AccountMailer mailer, PlatformTransactionManager transactions) {
        this.users=users; this.encoder=encoder; this.jdbc=jdbc; this.mailer=mailer;
        this.tx=new TransactionTemplate(transactions);
    }
    public static String normalize(String email) { return email.trim().toLowerCase(Locale.ROOT); }
    public static void validatePassword(String password, String confirmation) {
        if (password == null || password.length() < 15 || password.length() > 64
                || password.getBytes(StandardCharsets.UTF_8).length > 72 || password.isBlank())
            throw new AccountException(400, "Use uma senha de 15 a 64 caracteres, com no máximo 72 bytes. Prefira uma frase longa e exclusiva.");
        if (!password.equals(confirmation)) throw new AccountException(400, "As senhas não coincidem.");
    }
    // Transactions protect state only. SMTP happens after commit, outside database locks.
    public String register(AccountRequests.Register request) {
        validatePassword(request.password(), request.confirmation());
        mailer.requireAvailable();
        String email=normalize(request.email());
        String encoded=encoder.encode(request.password());
        String token=tx.execute(status -> {
            lockEmail(email);
            if (users.findByNormalizedEmail(email).isPresent()) return null;
            var user=new User(request.name().trim(), email, encoded);
            user.setEmailVerified(false);
            users.saveAndFlush(user);
            return issue(user.getId(), "VERIFY", 86400);
        });
        if (token != null) mailer.sendLink(email, "VERIFY", token);
        return REQUESTED;
    }
    public String requestLink(String address, String purpose) {
        mailer.requireAvailable();
        String email=normalize(address);
        String token=tx.execute(status -> {
            lockEmail(email);
            var user=users.findByNormalizedEmail(email).orElse(null);
            if (user == null || (purpose.equals("VERIFY") ? user.isEmailVerified()
                    : !user.isEmailVerified() || user.getPassword() == null)) return null;
            lockUser(user.getId());
            return issue(user.getId(), purpose, purpose.equals("VERIFY") ? 86400 : 1800);
        });
        if (token != null) mailer.sendLink(email, purpose, token);
        return REQUESTED;
    }
    public String verify(String token) {
        tx.executeWithoutResult(status -> {
            long id=consume(token, "VERIFY");
            jdbc.update("update users set email_verified=true where id=?",id);
            jdbc.update("update account_tokens set used_at=now() where user_id=? and purpose='VERIFY' and used_at is null",id);
        });
        return "E-mail confirmado. Você já pode entrar na sua conta.";
    }
    public String reset(AccountRequests.Reset request) {
        validatePassword(request.password(),request.confirmation());
        String encoded=encoder.encode(request.password());
        String email=tx.execute(status -> {
            long id=consume(request.token(), "RESET");
            jdbc.update("update users set password=?, auth_version=auth_version+1 where id=?",encoded,id);
            jdbc.update("update account_tokens set used_at=now() where user_id=? and used_at is null",id);
            return users.findById(id).orElseThrow().getEmail();
        });
        try { mailer.passwordChanged(email); }
        catch (AccountException failure) {
            return "Senha alterada e acessos anteriores revogados. Não foi possível enviar o aviso por e-mail. Você já pode entrar com a nova senha.";
        }
        return "Senha alterada. Entre novamente com sua nova senha.";
    }
    private String issue(long id,String purpose,int seconds) {
        jdbc.update("delete from account_tokens where expires_at < now()");
        jdbc.update("update account_tokens set used_at=now() where user_id=? and purpose=? and used_at is null",id,purpose);
        String token=AccountTokens.random();
        jdbc.update("insert into account_tokens(token_hash,user_id,purpose,expires_at) values(?,?,?,now()+(? * interval '1 second'))",
                AccountTokens.hash(token),id,purpose,seconds);
        return token;
    }
    private long consume(String token,String purpose) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw invalidLink();
        String hash=AccountTokens.hash(token);
        var ids=jdbc.queryForList("select user_id from account_tokens where token_hash=? and purpose=?",Long.class,hash,purpose);
        if (ids.size()!=1) throw invalidLink();
        long id=ids.getFirst(); lockUser(id);
        int used=jdbc.update("update account_tokens set used_at=now() where token_hash=? and purpose=? and used_at is null and expires_at>now()",hash,purpose);
        if (used!=1) throw invalidLink();
        return id;
    }
    private static AccountException invalidLink() { return new AccountException(400,"Link inválido, expirado ou já utilizado. Solicite um novo link."); }
    private void lockUser(long id) { jdbc.queryForObject("select id from users where id=? for update",Long.class,id); }
    public void lockEmail(String email) {
        jdbc.query("select pg_advisory_xact_lock(hashtextextended(?, 31415))",(org.springframework.jdbc.core.RowCallbackHandler) rs -> {}, email);
    }
}
