package com.investmanager.api.auth.lifecycle;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenDecoderFactory;
import org.springframework.security.oauth2.client.registration.*;
import org.springframework.security.oauth2.client.web.*;
import org.springframework.security.oauth2.core.*;
import org.springframework.mock.web.MockHttpServletRequest;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import static org.assertj.core.api.Assertions.*;

class GoogleOidcValidationTest {
    @Test void pkceStateAndNonceAreIncluded() {
        var clients=new GoogleSecurityConfig().googleClients("test-client","test-secret","http://localhost/callback");
        var resolver=new DefaultOAuth2AuthorizationRequestResolver(clients,"/oauth2/authorization");
        resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
        var request=new MockHttpServletRequest("GET","/oauth2/authorization/google");
        request.setServletPath("/oauth2/authorization/google");
        var authorization=resolver.resolve(request);
        assertThat(authorization.getState()).isNotBlank();
        assertThat(authorization.getAdditionalParameters()).containsKeys("code_challenge","nonce");
        assertThat(authorization.getAdditionalParameters().get("code_challenge_method")).isEqualTo("S256");
    }
    @Test void oidcDecoderRejectsWrongSignatureIssuerAudienceAndExpiredTokens() throws Exception {
        var key=new RSAKeyGenerator(2048).keyID("test-key").generate();
        var server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        byte[] jwks=("{\"keys\":["+key.toPublicJWK().toJSONString()+"]}").getBytes(StandardCharsets.UTF_8);
        server.createContext("/keys",exchange -> { exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,jwks.length); exchange.getResponseBody().write(jwks); exchange.close(); });
        server.start();
        try {
            var base=new GoogleSecurityConfig().googleClients("test-client","test-secret","http://localhost/callback").findByRegistrationId("google");
            var client=ClientRegistration.withClientRegistration(base).jwkSetUri("http://127.0.0.1:"+server.getAddress().getPort()+"/keys").build();
            var decoder=new OidcIdTokenDecoderFactory().createDecoder(client);
            long now=System.currentTimeMillis();
            for(int scenario=0;scenario<5;scenario++) {
                var claims=new JWTClaimsSet.Builder().issuer(scenario==1 ? "https://wrong.test" : "https://accounts.google.com")
                    .subject("stable-sub").audience(scenario==2 ? "wrong-client" : "test-client")
                    .issueTime(new Date(now-7200000)).expirationTime(new Date(scenario==3 ? now-3600000 : now+3600000)).build();
                var token=new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test-key").build(),claims);
                token.sign(new RSASSASigner(scenario==4 ? new RSAKeyGenerator(2048).generate() : key));
                if(scenario==0) assertThat(decoder.decode(token.serialize()).getSubject()).isEqualTo("stable-sub");
                else assertThatThrownBy(() -> decoder.decode(token.serialize())).isInstanceOf(org.springframework.security.oauth2.jwt.JwtException.class);
            }
        } finally { server.stop(0); }
    }
}
