package com.investmanager.api.auth.lifecycle;

import com.investmanager.api.user.entity.User;
import com.investmanager.api.user.repository.UserRepository;
import com.investmanager.api.auth.security.JwtService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import java.time.Instant;
import java.net.URI;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GoogleAuthenticationTest {
    private final UserRepository users=mock(UserRepository.class);
    private final AccountService accounts=mock(AccountService.class);
    private final GoogleAccountService google=new GoogleAccountService(users,accounts);
    private OidcUser identity() throws Exception {
        var identity=mock(OidcUser.class);
        when(identity.getEmailVerified()).thenReturn(true);
        when(identity.getEmail()).thenReturn("test@example.test");
        when(identity.getSubject()).thenReturn("stable-sub");
        when(identity.getIssuer()).thenReturn(URI.create("https://accounts.google.com").toURL());
        return identity;
    }
    @Test void verifiedIdentityCreatesAccountWithoutPassword() throws Exception {
        when(users.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        var user=google.resolve(identity());
        assertThat(user.getGoogleSubject()).isEqualTo("stable-sub");
        assertThat(user.isEmailVerified()).isTrue(); assertThat(user.getPassword()).isNull();
    }
    @Test void stableSubjectPreservesExistingIdentityEvenWhenEmailChanges() throws Exception {
        var user=new User("Existing","old@example.test",null); var identity=identity();
        when(users.findByGoogleSubject("stable-sub")).thenReturn(Optional.of(user));
        assertThat(google.resolve(identity)).isSameAs(user);
        verify(users,never()).saveAndFlush(any());
    }
    @Test void emailCoincidenceNeverLinksExistingAccount() throws Exception {
        when(users.findByNormalizedEmail("test@example.test")).thenReturn(Optional.of(new User("Existing","test@example.test","hash")));
        assertThatThrownBy(() -> google.resolve(identity())).isInstanceOf(AccountException.class);
        verify(users,never()).saveAndFlush(any());
    }
    @Test void unverifiedEmailAndWrongIssuerAreRejected() throws Exception {
        var identity=identity(); when(identity.getEmailVerified()).thenReturn(false);
        assertThatThrownBy(() -> google.resolve(identity)).isInstanceOf(AccountException.class);
        when(identity.getEmailVerified()).thenReturn(true);
        when(identity.getIssuer()).thenReturn(URI.create("https://invalid.example.test").toURL());
        assertThatThrownBy(() -> google.resolve(identity)).isInstanceOf(AccountException.class);
        verifyNoInteractions(users);
    }
    @Test void exchangeIsOriginBoundSingleUseAndChecksRevocation() {
        var jwt=mock(JwtService.class); var limiter=mock(AuthRateLimiter.class);
        var controller=new GoogleLoginController(users,jwt,limiter,"http://localhost:5173",true);
        var request=new MockHttpServletRequest(); request.addHeader("Origin","https://untrusted.test");
        var session=new MockHttpSession(); request.setSession(session);
        session.setAttribute(GoogleLoginController.PENDING,new GoogleLoginController.PendingLogin(1,0,Instant.now().plusSeconds(60)));
        assertThatThrownBy(() -> controller.exchange(request)).isInstanceOf(AccountException.class);
        request.removeHeader("Origin"); request.addHeader("Origin","http://localhost:5173");
        var user=mock(User.class); when(user.isEmailVerified()).thenReturn(true);
        when(users.findById(1L)).thenReturn(Optional.of(user)); when(jwt.generateToken(user)).thenReturn("application-jwt");
        assertThat(controller.exchange(request).token()).isEqualTo("application-jwt");
        assertThatThrownBy(() -> controller.exchange(request)).isInstanceOf(AccountException.class);
        session=new MockHttpSession(); request.setSession(session);
        session.setAttribute(GoogleLoginController.PENDING,new GoogleLoginController.PendingLogin(1,0,Instant.now().minusSeconds(1)));
        assertThatThrownBy(() -> controller.exchange(request)).isInstanceOf(AccountException.class);
        session=new MockHttpSession(); request.setSession(session);
        session.setAttribute(GoogleLoginController.PENDING,new GoogleLoginController.PendingLogin(1,0,Instant.now().plusSeconds(60)));
        when(user.getAuthVersion()).thenReturn(1L);
        assertThatThrownBy(() -> controller.exchange(request)).isInstanceOf(AccountException.class);
        verify(jwt,times(1)).generateToken(any());
    }
}
