package com.spesetracker.service;

import com.spesetracker.model.ExpenseReminder;
import com.spesetracker.model.User;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.HtmlUtils;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

// Invia l'email di promemoria tramite l'API HTTP di Brevo (piano gratuito, 300
// email al giorno).
//
// Prima si usava Resend con il mittente di prova onboarding@resend.dev, che
// consegna solo all'indirizzo con cui e' registrato l'account Resend: per
// chiunque altro risponde 403. L'account Resend e l'utente dell'app avevano
// email diverse, quindi nessun promemoria e' mai arrivato, e l'unica traccia era
// una riga d'errore nel log delle 08:00. Brevo invece accetta come mittente un
// indirizzo verificato con un clic (niente dominio da comprare) e consegna a
// qualunque destinatario.
//
// Niente SMTP (Gmail o simili): il piano gratuito di Render blocca le porte SMTP
// in uscita, quindi serve un provider con un'API HTTP.
//
// Un fallimento qui va sempre propagato, mai inghiottito: e' il chiamante a
// decidere se registrare la notifica come inviata.
@Slf4j
@Service
public class EmailNotificationService {

    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final String SENDER_NAME = "MySimpleEconomy";

    private final RestClient restClient;
    private final String apiKey;
    private final String fromAddress;

    public EmailNotificationService(
            RestClient.Builder restClientBuilder,
            @Value("${app.email.brevo-api-key}") String apiKey,
            @Value("${app.email.from-address}") String fromAddress
    ) {
        this.restClient = restClientBuilder.baseUrl("https://api.brevo.com/v3").build();
        this.apiKey = apiKey;
        this.fromAddress = fromAddress;

        // Avviso all'avvio, non un errore che ferma l'app: in locale e nei test
        // l'email non serve, e un deploy non deve cadere per una variabile mancante.
        String missing = missingConfiguration();
        if (missing != null) {
            log.warn("Email di promemoria disattivate: {}", missing);
        }
    }

    public void sendReminderNotification(User user, ExpenseReminder reminder) {
        // Con la configurazione incompleta la richiesta fallirebbe comunque, ma con
        // un 401 o un 400 di Brevo da decifrare. Qui l'errore dice cosa manca.
        String missing = missingConfiguration();
        if (missing != null) {
            throw new IllegalStateException("Email di promemoria non inviata: " + missing);
        }

        LocalDate today = LocalDate.now();
        long daysAway = ChronoUnit.DAYS.between(today, reminder.getNextDueDate());
        // Il singolare conta: "tra 1 giorni" e' l'avviso che si legge il giorno
        // prima della scadenza, cioe' quello che quasi tutti leggono.
        String when;
        if (daysAway <= 0) {
            when = "oggi";
        } else if (daysAway == 1) {
            when = "tra 1 giorno";
        } else {
            when = "tra " + daysAway + " giorni";
        }

        String subject = "Promemoria: " + reminder.getName() + " " + when;
        String body = "Il promemoria \"" + reminder.getName() + "\" scade il "
                + DATE_FORMAT.format(reminder.getNextDueDate()) + " (" + when + ").";

        // Su un 4xx/5xx RestClient lancia RestClientResponseException, il cui
        // messaggio contiene il corpo della risposta di Brevo (per esempio
        // {"code":"unauthorized","message":"Key not found"}): finisce nel log del job.
        restClient.post()
                .uri("/smtp/email")
                .header("api-key", apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(Map.of(
                        "sender", Map.of("name", SENDER_NAME, "email", fromAddress),
                        "to", List.of(Map.of("email", user.getEmail())),
                        "subject", subject,
                        // Brevo chiede htmlContent (textContent da solo non basta secondo la
                        // documentazione): si manda lo stesso testo, con il nome escapato.
                        "htmlContent", "<p>" + HtmlUtils.htmlEscape(body) + "</p>",
                        "textContent", body
                ))
                .retrieve()
                .toBodilessEntity();

        log.info("Email di promemoria inviata a {} per il promemoria {}", user.getEmail(), reminder.getId());
    }

    // null se la configurazione e' completa, altrimenti cosa manca.
    private String missingConfiguration() {
        if (apiKey == null || apiKey.isBlank()) {
            return "manca la variabile d'ambiente BREVO_API_KEY";
        }
        if (fromAddress == null || fromAddress.isBlank()) {
            return "manca la variabile d'ambiente EMAIL_FROM_ADDRESS (il mittente verificato su Brevo)";
        }
        return null;
    }
}
