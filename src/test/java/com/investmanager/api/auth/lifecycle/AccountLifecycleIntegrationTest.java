package com.investmanager.api.auth.lifecycle;

import com.investmanager.api.auth.security.JwtService;
import com.investmanager.api.user.entity.User;
import com.investmanager.api.user.repository.UserRepository;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "brapi.token=test", "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
    "investment.auth.google-enabled=true", "GOOGLE_CLIENT_ID=local-test-client", "GOOGLE_CLIENT_SECRET=local-test-secret"})
@Testcontainers
class AccountLifecycleIntegrationTest {
    @Container @ServiceConnection static PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:17-alpine");
    @MockitoBean AccountMailer mailer;
    @MockitoBean com.investmanager.api.quote.service.CotahistImportRunner warmup;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper json;
    @Autowired AccountService accounts;
    @LocalServerPort int port;
    private final HttpClient client=HttpClient.newHttpClient();
    private final String password="Uma frase de senha 123!";
    @BeforeEach void resetLimits() { jdbc.update("delete from auth_rate_limits"); }
    String email() { return UUID.randomUUID()+"@example.test"; }
    HttpResponse<String> post(String path, Object body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:"+port+path))
            .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofString());
    }
    HttpResponse<String> get(String path,String token) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:"+port+path)).header("Authorization","Bearer "+token).GET().build(),HttpResponse.BodyHandlers.ofString());
    }
    void register(String email) throws Exception {
        assertThat(post("/api/v1/auth/register",new AccountRequests.Register("Teste",email,password,password)).statusCode()).isEqualTo(200);
    }
    String link(String email,String purpose) {
        var token=org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mailer,atLeastOnce()).sendLink(eq(email),eq(purpose),token.capture());
        return token.getValue();
    }
    String login(String email,String pass) throws Exception {
        var response=post("/api/v1/auth/login",Map.of("email",email,"password",pass));
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).path("token").asString();
    }
    @Test void registrationVerificationResetAndRevocation() throws Exception {
        String email=email(); register(email);
        assertThat(users.findByNormalizedEmail(email).orElseThrow().isEmailVerified()).isFalse();
        assertThat(post("/api/v1/auth/login",Map.of("email",email,"password",password)).statusCode()).isEqualTo(403);
        String confirmation=link(email,"VERIFY");
        assertThat(jdbc.queryForObject("select count(*) from account_tokens where token_hash=?",Integer.class,AccountTokens.hash(confirmation))).isEqualTo(1);
        assertThat(post("/api/v1/auth/confirm-email",new AccountRequests.TokenRequest(confirmation)).statusCode()).isEqualTo(200);
        assertThat(post("/api/v1/auth/confirm-email",new AccountRequests.TokenRequest(confirmation)).statusCode()).isEqualTo(400);
        String old=login(email.toUpperCase(Locale.ROOT),password);
        assertThat(get("/api/v1/portfolios",old).statusCode()).isEqualTo(200);
        assertThat(post("/api/v1/auth/forgot-password",new AccountRequests.EmailRequest(email)).statusCode()).isEqualTo(200);
        String reset=link(email,"RESET"); String changed="Outra frase de senha 456!";
        assertThat(post("/api/v1/auth/reset-password",new AccountRequests.Reset(reset,changed,changed)).statusCode()).isEqualTo(200);
        assertThat(get("/api/v1/portfolios",old).statusCode()).isEqualTo(401);
        assertThat(post("/api/v1/auth/reset-password",new AccountRequests.Reset(reset,changed,changed)).statusCode()).isEqualTo(400);
        assertThat(post("/api/v1/auth/login",Map.of("email",email,"password",password)).statusCode()).isEqualTo(401);
        login(email,changed); verify(mailer).passwordChanged(email);
    }
    @Test void duplicateRegistrationDoesNotChangeIdentityOrPassword() throws Exception {
        String email=email(); register(email); var original=users.findByNormalizedEmail(email).orElseThrow();
        register(email.toUpperCase(Locale.ROOT));
        var after=users.findByNormalizedEmail(email).orElseThrow();
        assertThat(after.getId()).isEqualTo(original.getId()); assertThat(after.getPassword()).isEqualTo(original.getPassword());
        verify(mailer,times(1)).sendLink(eq(email),eq("VERIFY"),anyString());
    }
    @Test void concurrentDuplicateRegistrationsCreateOneUser() throws Exception {
        String email=email(); var body=new AccountRequests.Register("Teste",email,password,password);
        try(var executor=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var a=executor.submit(() -> accounts.register(body)); var b=executor.submit(() -> accounts.register(body));
            assertThat(a.get()).isEqualTo(b.get());
        }
        assertThat(jdbc.queryForObject("select count(*) from users where email=?",Integer.class,email)).isEqualTo(1);
        verify(mailer,times(1)).sendLink(eq(email),eq("VERIFY"),anyString());
    }
    @Test void rejectsExpiredInvalidAndSupersededTokens() throws Exception {
        String email=email(); register(email); String old=link(email,"VERIFY");
        assertThat(post("/api/v1/auth/resend-confirmation",new AccountRequests.EmailRequest(email)).statusCode()).isEqualTo(200);
        String fresh=link(email,"VERIFY"); assertThat(fresh).isNotEqualTo(old);
        assertThat(post("/api/v1/auth/confirm-email",new AccountRequests.TokenRequest(old)).statusCode()).isEqualTo(400);
        jdbc.update("update account_tokens set expires_at=now()-interval '1 second' where token_hash=?",AccountTokens.hash(fresh));
        assertThat(post("/api/v1/auth/confirm-email",new AccountRequests.TokenRequest(fresh)).statusCode()).isEqualTo(400);
        assertThat(post("/api/v1/auth/confirm-email",new AccountRequests.TokenRequest(AccountTokens.random())).statusCode()).isEqualTo(400);
    }
    @Test void resetDoesNotAcceptVerificationToken() throws Exception {
        String email=email(); register(email);
        assertThat(post("/api/v1/auth/reset-password",new AccountRequests.Reset(link(email,"VERIFY"),password,password)).statusCode()).isEqualTo(400);
    }
    @Test void malformedRegistrationAndWeakPasswordAreRejected() throws Exception {
        assertThat(post("/api/v1/auth/register",new AccountRequests.Register("Teste","not-email",password,password)).statusCode()).isEqualTo(400);
        assertThat(post("/api/v1/auth/register",new AccountRequests.Register("Teste",email(),"short","short")).statusCode()).isEqualTo(400);
        assertThat(post("/api/v1/auth/register",new AccountRequests.Register("Teste",email(),password,password+"x")).statusCode()).isEqualTo(400);
        verifyNoInteractions(mailer);
    }
    @Test void genericRecoveryResponseAndRateLimit() throws Exception {
        String existing=email(), missing=email(); users.saveAndFlush(new User("Teste",existing,encoder.encode(password)));
        var yes=post("/api/v1/auth/forgot-password",new AccountRequests.EmailRequest(existing));
        var no=post("/api/v1/auth/forgot-password",new AccountRequests.EmailRequest(missing));
        assertThat(no.statusCode()).isEqualTo(200); assertThat(no.body()).isEqualTo(yes.body());
        for(int i=0;i<2;i++) post("/api/v1/auth/forgot-password",new AccountRequests.EmailRequest(missing));
        assertThat(post("/api/v1/auth/forgot-password",new AccountRequests.EmailRequest(missing)).statusCode()).isEqualTo(429);
    }
    @Test void mailFailureIsNotReportedAsSuccessAndLegacyUrlCannotBypassActivation() throws Exception {
        doThrow(new AccountException(503,"E-mail indisponível")).when(mailer).requireAvailable();
        String email=email();
        assertThat(post("/api/v1/auth/register",new AccountRequests.Register("Teste",email,password,password)).statusCode()).isEqualTo(503);
        assertThat(users.findByNormalizedEmail(email)).isEmpty();
        reset(mailer);
        assertThat(post("/api/v1/users",Map.of("name","Teste","email",email,"password",password)).statusCode()).isEqualTo(202);
        assertThat(post("/api/v1/auth/login",Map.of("email",email,"password",password)).statusCode()).isEqualTo(403);
    }
    @Test void existingUsersRemainActiveAndCannotReadAnotherPortfolio() throws Exception {
        var first=users.saveAndFlush(new User("Legacy",email(),encoder.encode(password)));
        var second=users.saveAndFlush(new User("Other",email(),encoder.encode(password)));
        Long portfolio=jdbc.queryForObject("insert into portfolios(name,user_id,created_at) values('Synthetic',?,now()) returning id",Long.class,first.getId());
        String firstToken=login(first.getEmail(),password), secondToken=login(second.getEmail(),password);
        assertThat(get("/api/v1/portfolios/"+portfolio,firstToken).statusCode()).isEqualTo(200);
        assertThat(get("/api/v1/portfolios/"+portfolio,secondToken).statusCode()).isEqualTo(404);
        String legacy=io.jsonwebtoken.Jwts.builder().subject(first.getId().toString()).expiration(new Date(System.currentTimeMillis()+60000))
            .signWith(io.jsonwebtoken.security.Keys.hmacShaKeyFor(io.jsonwebtoken.io.Decoders.BASE64.decode("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="))).compact();
        assertThat(get("/api/v1/portfolios",legacy).statusCode()).isEqualTo(200);
    }
    @Test void googleAuthorizationStartsWithPkceAndRejectsInvalidCallbackState() throws Exception {
        var response=client.send(HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/oauth2/authorization/google")).GET().build(),HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(302);
        String location=response.headers().firstValue("Location").orElseThrow();
        assertThat(location).startsWith("https://accounts.google.com/").contains("code_challenge=","code_challenge_method=S256","state=","nonce=");
        var rejected=client.send(HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/login/oauth2/code/google?state=invalid&code=invalid")).GET().build(),HttpResponse.BodyHandlers.ofString());
        assertThat(rejected.statusCode()).isEqualTo(302);
        assertThat(rejected.headers().firstValue("Location").orElseThrow()).isEqualTo("http://localhost:5173/login?error=google");
        assertThat(post("/api/v1/auth/google/exchange",Map.of()).statusCode()).isEqualTo(403);
    }
}
