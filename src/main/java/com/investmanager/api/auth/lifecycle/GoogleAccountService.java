package com.investmanager.api.auth.lifecycle;

import com.investmanager.api.user.entity.User;
import com.investmanager.api.user.repository.UserRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GoogleAccountService {
    private final UserRepository users;
    private final AccountService accounts;
    public GoogleAccountService(UserRepository users, AccountService accounts) { this.users=users; this.accounts=accounts; }
    /** Called only after Spring validates the signature, issuer, audience, expiry and nonce. */
    @Transactional
    public User resolve(OidcUser identity) {
        if (identity == null || !Boolean.TRUE.equals(identity.getEmailVerified())
                || identity.getEmail()==null || identity.getSubject()==null || identity.getSubject().isBlank())
            throw new AccountException(401,"Não foi possível confirmar a identidade Google.");
        String issuer=identity.getIssuer().toString();
        if (!issuer.equals("https://accounts.google.com") && !issuer.equals("accounts.google.com"))
            throw new AccountException(401,"Provedor de identidade inválido.");
        accounts.lockEmail("google-sub:"+identity.getSubject());
        var known=users.findByGoogleSubject(identity.getSubject());
        if (known.isPresent()) return known.get();
        String email=AccountService.normalize(identity.getEmail());
        if (email.length()>150 || identity.getSubject().length()>255)
            throw new AccountException(400,"Não foi possível cadastrar esta identidade Google.");
        accounts.lockEmail(email);
        if (users.findByNormalizedEmail(email).isPresent())
            throw new AccountException(409,"Não é possível associar automaticamente esta identidade. Entre pelo método original da sua conta.");
        String name=identity.getFullName();
        if (name==null || name.isBlank()) name="Usuário Google";
        var user=new User(name.substring(0,Math.min(name.length(),100)),email,null);
        user.setGoogleSubject(identity.getSubject());
        user.setEmailVerified(true);
        return users.saveAndFlush(user);
    }
}
