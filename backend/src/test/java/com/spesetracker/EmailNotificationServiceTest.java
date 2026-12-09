package com.spesetracker;

import com.spesetracker.model.ExpenseReminder;
import com.spesetracker.model.User;
import com.spesetracker.service.EmailNotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * L'unica email che l'applicazione manda davvero.
 *
 * <p>Nel giro precedente avevo scritto che testarla richiedeva uno stub HTTP e che la logica
 * andasse prima estratta dal costruttore. Era sbagliato due volte:
 * {@link MockRestServiceServer#bindTo(RestClient.Builder)} si lega al <em>builder</em>, quindi il
 * servizio si costruisce a mano e il test resta puro — niente Spring, niente container, nessuna
 * dipendenza in piu' oltre a spring-boot-starter-test, che c'era gia'.
 *
 * <p>Vale la pena averlo: e' l'unico testo che esce dall'applicazione e arriva a una persona, e
 * nessuno lo rilegge prima che parta.
 */
class EmailNotificationServiceTest {

    private static final String CHIAVE = "xkeysib-chiave-di-prova";
    private static final String URL = "https://api.brevo.com/v3/smtp/email";
    private static final String MITTENTE = "promemoria@example.com";

    private MockRestServiceServer brevo;
    private EmailNotificationService servizio;

    @BeforeEach
    void preparaIlFintoBrevo() {
        RestClient.Builder builder = RestClient.builder();
        brevo = MockRestServiceServer.bindTo(builder).build();
        servizio = new EmailNotificationService(builder, CHIAVE, MITTENTE);
    }

    private User utente() {
        User user = new User();
        user.setEmail("andrea@example.com");
        return user;
    }

    private ExpenseReminder promemoria(String nome, LocalDate scadenza) {
        return ExpenseReminder.builder().name(nome).nextDueDate(scadenza).build();
    }

    /** Un promemoria che scade fra i giorni indicati a partire da oggi. */
    private ExpenseReminder fraGiorni(long giorni) {
        return promemoria("Bollo auto", LocalDate.now().plusDays(giorni));
    }

    // ------------------------------------------------------------------
    // La richiesta
    // ------------------------------------------------------------------

    /**
     * La forma della richiesta che Brevo accetta: chiave nell'intestazione {@code api-key}
     * (non un Bearer), mittente e destinatari come oggetti, testo in {@code textContent}.
     */
    @Test
    void mandaLaRichiestaABrevoConChiaveDestinatarioEContenuto() {
        LocalDate scadenza = LocalDate.now().plusDays(5);
        brevo.expect(requestTo(URL))
                .andExpect(method(org.springframework.http.HttpMethod.POST))
                .andExpect(header("api-key", CHIAVE))
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.sender.email").value(MITTENTE))
                .andExpect(jsonPath("$.to[0].email").value("andrea@example.com"))
                .andExpect(jsonPath("$.subject").value("Promemoria: Bollo auto tra 5 giorni"))
                .andExpect(jsonPath("$.textContent").value(
                        "Il promemoria \"Bollo auto\" scade il "
                                + scadenza.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"))
                                + " (tra 5 giorni)."))
                .andExpect(jsonPath("$.htmlContent").value(
                        "<p>Il promemoria &quot;Bollo auto&quot; scade il "
                                + scadenza.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"))
                                + " (tra 5 giorni).</p>"))
                .andRespond(withSuccess("{\"messageId\":\"<abc@smtp-relay.mailin.fr>\"}", org.springframework.http.MediaType.APPLICATION_JSON));

        servizio.sendReminderNotification(utente(), promemoria("Bollo auto", scadenza));

        brevo.verify();
    }

    // ------------------------------------------------------------------
    // Quando scade
    // ------------------------------------------------------------------

    /**
     * Il bug che questo test ha fatto emergere: fino a ieri qui c'era scritto
     * <em>"tra 1 giorni"</em>. E' l'avviso del giorno prima della scadenza, cioe' quello che
     * quasi tutti leggono — l'unico che arriva quando c'e' ancora tempo per agire.
     */
    @Test
    void ilGiornoPrimaUsaIlSingolare() {
        attendiOggettoCheContiene("tra 1 giorno");

        servizio.sendReminderNotification(utente(), fraGiorni(1));

        brevo.verify();
    }

    @Test
    void oltreIlGiornoUsaIlPlurale() {
        attendiOggettoCheContiene("tra 3 giorni");

        servizio.sendReminderNotification(utente(), fraGiorni(3));

        brevo.verify();
    }

    @Test
    void ilGiornoStessoDiceOggi() {
        attendiOggettoCheContiene("oggi");

        servizio.sendReminderNotification(utente(), fraGiorni(0));

        brevo.verify();
    }

    /**
     * Una scadenza gia' passata dice comunque "oggi", non "tra -2 giorni". Capita quando il job
     * delle notifiche gira dopo un fermo: l'avviso e' in ritardo, ma resta leggibile.
     */
    @Test
    void unaScadenzaGiaPassataDiceOggiENonUnNumeroNegativo() {
        attendiOggettoCheContiene("oggi");

        servizio.sendReminderNotification(utente(), fraGiorni(-2));

        brevo.verify();
    }

    // ------------------------------------------------------------------
    // Errori
    // ------------------------------------------------------------------

    /**
     * La premessa su cui poggia il test della notifica non consumata
     * ({@code ExpenseReminderNotificationTest}): un errore qui deve <em>propagare</em>. Se questo
     * servizio inghiottisse il fallimento, il chiamante segnerebbe la notifica come inviata e
     * l'utente non riceverebbe mai l'avviso — senza che nulla, da nessuna parte, lo segnali.
     */
    @Test
    void unErroreDiBrevoPropagaInveceDiEssereInghiottito() {
        brevo.expect(requestTo(URL))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        assertThatThrownBy(() -> servizio.sendReminderNotification(utente(), fraGiorni(3)))
                .isInstanceOf(RestClientResponseException.class);
    }

    @Test
    void ancheUnGuastoDelServizioPropaga() {
        brevo.expect(requestTo(URL))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertThatThrownBy(() -> servizio.sendReminderNotification(utente(), fraGiorni(3)))
                .isInstanceOf(RestClientResponseException.class);
    }

    // Una risposta vuota va bene: il corpo non viene letto (toBodilessEntity).
    @Test
    void unaRispostaSenzaCorpoNonEUnProblema() {
        brevo.expect(requestTo(URL)).andRespond(withSuccess());

        assertThatCode(() -> servizio.sendReminderNotification(utente(), fraGiorni(3)))
                .doesNotThrowAnyException();
    }

    /**
     * Il messaggio d'errore deve riportare la risposta di Brevo: e' l'unica cosa che si legge
     * nel log di Render quando un invio fallisce. Con Resend il rifiuto era un 403 ("puoi
     * mandare email di prova solo a te stesso") e per capirlo serviva il corpo, non il codice.
     */
    @Test
    void ilRifiutoDiBrevoArrivaNelMessaggioDErrore() {
        brevo.expect(requestTo(URL))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .body("{\"code\":\"unauthorized\",\"message\":\"Key not found\"}"));

        assertThatThrownBy(() -> servizio.sendReminderNotification(utente(), fraGiorni(3)))
                .isInstanceOf(RestClientResponseException.class)
                .hasMessageContaining("Key not found");
    }

    /**
     * Senza chiave non si chiama nemmeno Brevo: l'errore dice quale variabile manca su Render,
     * invece di un 401 da decifrare. Nessuna richiesta attesa dal finto server: se il servizio
     * la facesse comunque, {@code verify()} fallirebbe.
     */
    @Test
    void senzaChiaveLErroreDiceQualeVariabileManca() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer nessunaChiamata = MockRestServiceServer.bindTo(builder).build();
        EmailNotificationService senzaChiave = new EmailNotificationService(builder, "", MITTENTE);

        assertThatThrownBy(() -> senzaChiave.sendReminderNotification(utente(), fraGiorni(3)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BREVO_API_KEY");
        nessunaChiamata.verify();
    }

    /**
     * Brevo rifiuta un mittente non verificato. Un mittente "di comodo" predefinito, come era
     * onboarding@resend.dev, e' proprio la trappola da cui veniamo: meglio un errore esplicito.
     */
    @Test
    void senzaMittenteLErroreDiceQualeVariabileManca() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer nessunaChiamata = MockRestServiceServer.bindTo(builder).build();
        EmailNotificationService senzaMittente = new EmailNotificationService(builder, CHIAVE, " ");

        assertThatThrownBy(() -> senzaMittente.sendReminderNotification(utente(), fraGiorni(3)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EMAIL_FROM_ADDRESS");
        nessunaChiamata.verify();
    }

    private void attendiOggettoCheContiene(String quando) {
        brevo.expect(requestTo(URL))
                .andExpect(jsonPath("$.subject").value("Promemoria: Bollo auto " + quando))
                .andExpect(jsonPath("$.textContent").value(org.hamcrest.Matchers.containsString("(" + quando + ")")))
                .andRespond(withSuccess());
    }
}
