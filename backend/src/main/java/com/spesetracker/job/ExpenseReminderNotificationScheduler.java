package com.spesetracker.job;

import com.spesetracker.model.ExpenseReminder;
import com.spesetracker.repository.ExpenseReminderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class ExpenseReminderNotificationScheduler {

    private final ExpenseReminderRepository expenseReminderRepository;
    private final ExpenseReminderNotificationService notificationService;

    // Ogni giorno alle 05:08, PRIMA del job delle 05:10 che avanza le scadenze:
    // qui si decide solo se inviare un'email di preavviso.
    //
    // L'ordine conta. Prima girava alle 08:00, dopo l'avanzamento: il giorno della
    // scadenza il promemoria era gia' passato alla ricorrenza successiva, e
    // l'avviso "scade oggi" non partiva mai. Con "avvisami 0 giorni prima" non
    // arrivava nessuna email. Gira prima, ma non c'e' rischio di avvisare per una
    // data gia' superata: shouldNotify esclude le scadenze passate.
    //
    // L'orario e' quello del server (UTC su Render): le 06:08 in Italia d'inverno,
    // le 07:08 d'estate.
    @Scheduled(cron = "0 8 5 * * *")
    public void sendDueNotifications() {
        LocalDate today = LocalDate.now();

        List<UUID> candidateIds = expenseReminderRepository
                .findByActiveTrueAndNotifyDaysBeforeIsNotNull()
                .stream()
                .map(ExpenseReminder::getId)
                .toList();

        for (UUID reminderId : candidateIds) {
            try {
                notificationService.notifyIfDue(reminderId, today);
            } catch (Exception e) {
                log.error("Errore nell'invio della notifica per il promemoria {}", reminderId, e);
            }
        }
    }
}
