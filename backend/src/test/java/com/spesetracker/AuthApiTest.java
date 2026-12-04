package com.spesetracker;

import com.spesetracker.security.JwtProperties;
import com.spesetracker.security.JwtService;
import com.spesetracker.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// Registrazione, login e protezione degli endpoint: è il perimetro di sicurezza
// dell'applicazione, prima non coperto da nessun test.
class AuthApiTest extends AbstractIntegrationTest {

    @Autowired
    private JwtService jwtService;

    @Autowired
    private JwtProperties jwtProperties;

    /** Un token firmato con il segreto vero dell'applicazione ma con la durata scelta dal test. */
    private String tokenConDurata(UUID userId, String email, long durataMs) {
        JwtProperties breve = new JwtProperties();
        breve.setSecret(jwtProperties.getSecret());
        breve.setExpirationMs(durataMs);
        return new JwtService(breve).generateToken(userId, email);
    }

    private String randomEmail() {
        return "auth+" + UUID.randomUUID() + "@example.com";
    }

    private String registerBody(String email, String password) {
        return """
                {"email":"%s","password":"%s"}
                """.formatted(email, password);
    }

    @Test
    void registerReturnsTokenAndEmail() throws Exception {
        String email = randomEmail();

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody(email, "password123")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andExpect(jsonPath("$.email").value(email));
    }

    @Test
    void registerRejectsDuplicateEmail() throws Exception {
        String email = randomEmail();
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody(email, "password123")))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody(email, "password123")))
                .andExpect(status().isConflict());
    }

    @Test
    void registerRejectsInvalidEmailAndShortPassword() throws Exception {
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody("non-una-email", "password123")))
                .andExpect(status().isBadRequest());

        // La password ha un minimo di 8 caratteri (RegisterRequest).
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody(randomEmail(), "corta")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void loginSucceedsWithCorrectCredentialsAndFailsOtherwise() throws Exception {
        String email = randomEmail();
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody(email, "password123")))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody(email, "password123")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isNotEmpty());

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody(email, "password-sbagliata")))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody(randomEmail(), "password123")))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void protectedEndpointsRequireAValidToken() throws Exception {
        mockMvc.perform(get("/api/categories"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/categories").header("Authorization", "Bearer non-un-jwt"))
                .andExpect(status().isUnauthorized());

        String token = api.registerAndLogin();
        mockMvc.perform(get("/api/categories").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
    }

    @Test
    void tokenOfOneUserNeverSeesAnotherUsersData() throws Exception {
        String alice = api.registerAndLogin();
        String bob = api.registerAndLogin();
        api.createCategory(alice, "Solo-di-Alice", "EXPENSE");

        assertThat(api.json(mockMvc.perform(get("/api/categories")
                        .header("Authorization", "Bearer " + bob))
                .andExpect(status().isOk())
                .andReturn()))
                .isEmpty();
    }

    // Il motivo per cui il rinnovo esiste: un token vicino alla scadenza viene scambiato con
    // uno di durata piena, e quello nuovo apre le stesse porte del vecchio.
    @Test
    void refreshScambiaUnTokenValidoConUnoDiDurataPiena() throws Exception {
        String email = randomEmail();
        UUID userId = jwtService.extractUserId(api.registerAndLogin(email, "password123"));
        String quasiScaduto = tokenConDurata(userId, email, 60_000);

        String nuovo = api.json(mockMvc.perform(post("/api/auth/refresh")
                                .header("Authorization", "Bearer " + quasiScaduto))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.email").value(email))
                        .andReturn())
                .get("token").asText();

        assertThat(jwtService.extractUserId(nuovo)).isEqualTo(userId);
        assertThat(jwtService.extractClaims(nuovo).getExpiration().toInstant())
                .isAfter(Instant.now().plus(Duration.ofDays(300)));
        mockMvc.perform(get("/api/categories").header("Authorization", "Bearer " + nuovo))
                .andExpect(status().isOk());
    }

    // Il rinnovo sta sotto /api/auth, che e' pubblico: senza la regola dedicata in
    // SecurityConfig una richiesta senza token arriverebbe al controller e diventerebbe un 500.
    // Un token scaduto non si rinnova: altrimenti la scadenza non varrebbe nulla.
    @Test
    void refreshRifiutaRichiesteSenzaTokenValido() throws Exception {
        mockMvc.perform(post("/api/auth/refresh"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/auth/refresh").header("Authorization", "Bearer non-un-jwt"))
                .andExpect(status().isUnauthorized());

        String email = randomEmail();
        UUID userId = jwtService.extractUserId(api.registerAndLogin(email, "password123"));
        String scaduto = tokenConDurata(userId, email, -1_000);
        mockMvc.perform(post("/api/auth/refresh").header("Authorization", "Bearer " + scaduto))
                .andExpect(status().isUnauthorized());
    }
}
