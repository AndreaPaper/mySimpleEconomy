package com.spesetracker.service.bankimport;

import com.spesetracker.dto.bankimport.*;
import com.spesetracker.model.BankCategoryMapping;
import com.spesetracker.model.BankImportExclusion;
import com.spesetracker.model.Category;
import com.spesetracker.model.ExpenseReminder;
import com.spesetracker.model.RecurringTransaction;
import com.spesetracker.model.Transaction;
import com.spesetracker.model.enums.BankSource;
import com.spesetracker.model.enums.CategoryType;
import com.spesetracker.model.enums.TransactionType;
import com.spesetracker.repository.BankCategoryMappingRepository;
import com.spesetracker.repository.BankImportExclusionRepository;
import com.spesetracker.repository.ExpenseReminderRepository;
import com.spesetracker.repository.RecurringTransactionRepository;
import com.spesetracker.repository.TransactionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

// Confronta l'estratto conto con quello che l'utente ha gia' in archivio e
// propone cosa fare riga per riga. Non scrive niente: tutte le decisioni
// passano dall'anteprima e le applica il commit.
@Service
@RequiredArgsConstructor
public class BankImportAnalysisService {

    // Fra l'autorizzazione di un pagamento e la sua contabilizzazione passano di
    // norma uno o due giorni; cinque danno margine ai fine settimana senza
    // arrivare ad abbracciare la spesa della settimana dopo.
    private static final int PROVISIONAL_MATCH_DAYS = 5;

    // Sotto questo scarto una spesa e una ricorrente si somigliano abbastanza da
    // meritare una segnalazione: bollette e rate variano poco. Con una categoria
    // diversa serve anche il nome della regola nella descrizione: vedi
    // looksLikeRecurring.
    private static final BigDecimal RECURRING_TOLERANCE = new BigDecimal("0.20");

    // Una ricorrente mensile non cade mai al giorno esatto (weekend, festivi),
    // ma nemmeno a due settimane di distanza. È anche il confine fra lo stipendio e
    // un'altra entrata nella sua categoria: un accredito prende il posto dello stipendio
    // solo entro questi giorni dalla scadenza; tutto il resto (la tredicesima del 16 con
    // lo stipendio il 27, un rimborso, un premio) si somma.
    static final int RECURRING_MATCH_DAYS = 5;

    private final IntesaSanpaoloParser intesaParser;
    private final TransactionRepository transactionRepository;
    private final RecurringTransactionRepository recurringRepository;
    private final ExpenseReminderRepository expenseReminderRepository;
    private final BankCategoryMappingRepository mappingRepository;
    private final BankImportExclusionRepository exclusionRepository;
    private final SalaryCategoryResolver salaryResolver;

    @Transactional(readOnly = true)
    public BankImportPreviewResponse analyze(UUID userId, BankSource source, MultipartFile file) throws IOException {
        List<BankStatementRow> rows = parse(source, file.getInputStream());

        LocalDate firstDate = rows.stream().map(BankStatementRow::date).min(Comparator.naturalOrder()).orElseThrow();
        LocalDate lastDate = rows.stream().map(BankStatementRow::date).max(Comparator.naturalOrder()).orElseThrow();

        Set<String> knownFingerprints = new HashSet<>(transactionRepository.findImportFingerprints(userId));
        List<Transaction> provisional = transactionRepository.findByUserIdAndImportProvisionalTrue(userId);
        // Il confronto con le transazioni già in archivio si limita al periodo del
        // file: fuori da li' non ci puo' essere un doppione. Allargato ai mesi interi
        // che il file tocca, perché i promemoria registrano la loro spesa fissa il
        // primo del mese, anche quando il file comincia il 20: ogni confronto qui
        // sotto filtra comunque per data.
        LocalDate rangeFrom = firstDate.minusDays(PROVISIONAL_MATCH_DAYS);
        LocalDate rangeTo = lastDate.plusDays(PROVISIONAL_MATCH_DAYS);
        List<Transaction> inRange = transactionRepository.findByUserIdAndOccurredOnBetween(
                userId,
                rangeFrom.isBefore(firstDate.withDayOfMonth(1)) ? rangeFrom : firstDate.withDayOfMonth(1),
                rangeTo.isAfter(YearMonth.from(lastDate).atEndOfMonth()) ? rangeTo : YearMonth.from(lastDate).atEndOfMonth());
        List<RecurringTransaction> recurring = recurringRepository.findByUserIdAndActiveTrue(userId);
        List<ExpenseReminder> reminders = expenseReminderRepository.findByUserIdAndActiveTrue(userId);

        Map<String, BankCategoryMapping> mappings = mappingRepository.findByUserIdAndSource(userId, source).stream()
                .collect(Collectors.toMap(
                        m -> mappingKey(m.getBankCategory(), m.getTransactionType()), m -> m, (a, b) -> a));
        List<BankImportExclusion> exclusions = exclusionRepository.findByUserIdAndSource(userId, source);

        // La categoria stipendio del profilo, da proporre per la categoria con
        // cui la banca chiama l'accredito. Null se lo stipendio non e' ancora
        // configurato: in quel caso non c'e' niente da proporre.
        UUID salaryCategoryId = salaryResolver.profileSalaryCategory(userId).map(Category::getId).orElse(null);

        List<BankImportRowPreview> previews = new ArrayList<>();
        Map<String, BankCategoryMappingDto> unmapped = new LinkedHashMap<>();
        // Una provvisoria puo' essere il definitivo di una sola riga: senza
        // questo, due spese uguali si abbinerebbero entrambe alla stessa.
        Set<UUID> claimedProvisional = new HashSet<>();
        // Lo stesso per le occorrenze delle regole ricorrenti (transazioni generate e
        // regole non ancora scadute): una sola riga può prenderne il posto.
        Set<UUID> claimedRecurring = new HashSet<>();

        for (BankStatementRow row : rows) {
            TransactionType type = row.amount().signum() < 0 ? TransactionType.EXPENSE : TransactionType.INCOME;
            BigDecimal amount = row.amount().abs();
            String fingerprint = BankFingerprints.of(row.date(), row.amount(), row.operation(), row.details());
            String description = BankDescriptions.describe(row.operation(), row.details());

            BankCategoryMapping mapping = mappings.get(mappingKey(row.bankCategory(), type));
            UUID categoryId = mapping != null && mapping.getCategory() != null ? mapping.getCategory().getId() : null;
            boolean mappedToSkip = mapping != null && mapping.getCategory() == null;

            BankImportOutcome outcome;
            UUID matchedTransactionId = null;
            UUID matchedRecurringId = null;
            UUID matchedReminderId = null;
            String conflict = null;

            if (knownFingerprints.contains(fingerprint)) {
                outcome = BankImportOutcome.GIA_IMPORTATA;
            } else if (mappedToSkip || matchesExclusion(row, exclusions)) {
                outcome = BankImportOutcome.ESCLUSA;
            } else {
                Optional<Transaction> provisionalMatch = row.booked()
                        ? findProvisionalMatch(provisional, claimedProvisional, row.date(), amount, type,
                                row.searchableText())
                        : Optional.empty();

                if (provisionalMatch.isPresent()) {
                    Transaction match = provisionalMatch.get();
                    claimedProvisional.add(match.getId());
                    outcome = BankImportOutcome.AGGIORNA_PROVVISORIA;
                    matchedTransactionId = match.getId();
                    conflict = "Importata quando era ancora provvisoria: " + describeTransaction(match);
                } else if (!row.booked() && settledVersion(inRange, row.date(), amount, type).isPresent()) {
                    // Un export vecchio ripassato dopo uno piu' recente: qui la
                    // riga e' ancora provvisoria, ma in archivio c'e' gia' la sua
                    // versione definitiva, con un'altra impronta. Senza questo
                    // controllo rientrerebbe come nuova e sarebbe un doppione.
                    outcome = BankImportOutcome.SOSPETTO_MANUALE;
                    conflict = "Sembra la versione provvisoria di un movimento già definitivo in archivio: "
                            + describeTransaction(settledVersion(inRange, row.date(), amount, type).get());
                } else {
                    // La categoria con cui confrontare la riga: quella mappata o, per una
                    // categoria della banca non ancora mappata che è chiaramente lo
                    // stipendio, quella dello stipendio del profilo.
                    UUID effectiveCategoryId = categoryId != null
                            ? categoryId
                            : salaryCategoryId != null && salaryResolver.looksLikeSalary(row.bankCategory(), type)
                                    ? salaryCategoryId
                                    : null;
                    // La tredicesima (o la quattordicesima), quando la banca la chiama così:
                    // un'entrata in più, mai l'occorrenza di una regola. Senza questo, arrivata
                    // nella categoria dello stipendio a pochi giorni dalla sua scadenza, ne
                    // prenderebbe il posto, e lo stipendio vero entrerebbe come doppione.
                    boolean extraMonthlyPay = type == TransactionType.INCOME
                            && BankDescriptions.namesExtraMonthlyPay(row.searchableText());
                    RecurringOccurrence occurrence = extraMonthlyPay ? null : findRecurringOccurrence(
                            inRange, recurring, claimedRecurring, row.date(), amount, type, effectiveCategoryId);
                    if (occurrence == null && !extraMonthlyPay) {
                        occurrence = findReminderOccurrence(
                                inRange, reminders, claimedRecurring, row.date(), amount, type, effectiveCategoryId);
                    }
                    Optional<Transaction> manual = occurrence != null
                            ? Optional.empty()
                            : findManualDuplicate(inRange, row.date(), amount, type);
                    String recurringConflict = occurrence != null || manual.isPresent() || extraMonthlyPay
                            ? null
                            : findRecurringConflict(inRange, recurring, row.date(), amount, type, categoryId,
                                    row.searchableText());
                    if (occurrence != null) {
                        outcome = BankImportOutcome.SOSTITUISCE_RICORRENTE;
                        if (occurrence.generated() != null) {
                            claimedRecurring.add(occurrence.generated().getId());
                            matchedTransactionId = occurrence.generated().getId();
                            conflict = (occurrence.generated().getExpenseReminder() != null
                                    ? "Prende il posto della spesa fissa del promemoria: "
                                    : "Prende il posto della transazione della regola: ")
                                    + describeTransaction(occurrence.generated());
                        } else if (occurrence.reminder() != null) {
                            claimedRecurring.add(occurrence.reminder().getId());
                            matchedReminderId = occurrence.reminder().getId();
                            conflict = "È la spesa fissa del promemoria " + occurrence.reminder().getName()
                                    + " per " + MONTH_FORMAT.format(YearMonth.from(row.date()))
                                    + ": entra legata al promemoria, che non la conterà una seconda volta";
                        } else {
                            claimedRecurring.add(occurrence.rule().getId());
                            matchedRecurringId = occurrence.rule().getId();
                            conflict = "È la scadenza del " + DAY_FORMAT.format(occurrence.rule().getNextDueDate())
                                    + " della regola " + occurrence.rule().getName()
                                    + ": entra al suo posto, e la regola non la genererà una seconda volta";
                        }
                        if (categoryId == null) {
                            categoryId = effectiveCategoryId;
                        }
                    } else if (manual.isPresent()) {
                        outcome = BankImportOutcome.SOSPETTO_MANUALE;
                        conflict = "Già presente, scritta a mano: " + describeTransaction(manual.get());
                    } else if (recurringConflict != null) {
                        outcome = BankImportOutcome.SOSPETTO_RICORRENTE;
                        conflict = recurringConflict;
                    } else {
                        outcome = BankImportOutcome.NUOVA;
                    }
                }
            }

            boolean needsCategory = mapping == null
                    && outcome != BankImportOutcome.GIA_IMPORTATA
                    && outcome != BankImportOutcome.ESCLUSA;
            if (needsCategory) {
                collectUnmapped(unmapped, row, type, description, salaryCategoryId);
            }

            previews.add(new BankImportRowPreview(
                    row.rowNumber(),
                    row.date(),
                    description,
                    row.operation(),
                    row.details(),
                    bankCategoryLabel(row.bankCategory()),
                    amount,
                    type,
                    !row.booked(),
                    outcome,
                    categoryId,
                    matchedTransactionId,
                    matchedRecurringId,
                    matchedReminderId,
                    conflict,
                    outcome == BankImportOutcome.NUOVA
                            || outcome == BankImportOutcome.AGGIORNA_PROVVISORIA
                            || outcome == BankImportOutcome.SOSTITUISCE_RICORRENTE));
        }

        // Le proposte di esclusione hanno senso solo la prima volta: dopo, la
        // lista dell'utente e' la risposta, anche se e' vuota per sua scelta.
        List<BankImportExclusionDto> suggested = exclusions.isEmpty()
                ? BankExclusionSuggestions.suggest(rows)
                : List.of();

        return new BankImportPreviewResponse(
                previews,
                List.copyOf(unmapped.values()),
                exclusions.stream().map(e -> new BankImportExclusionDto(e.getPattern(), e.getNote())).toList(),
                suggested,
                summarize(previews, unmapped.size(), firstDate, lastDate));
    }

    private List<BankStatementRow> parse(BankSource source, InputStream stream) throws IOException {
        // Un solo formato per ora; lo switch e' il punto in cui aggiungerne altri.
        return switch (source) {
            case INTESA_SANPAOLO -> intesaParser.parse(stream);
        };
    }

    private void collectUnmapped(
            Map<String, BankCategoryMappingDto> unmapped, BankStatementRow row, TransactionType type, String sample,
            UUID salaryCategoryId) {
        String key = mappingKey(row.bankCategory(), type);
        BankCategoryMappingDto existing = unmapped.get(key);
        if (existing == null) {
            // La categoria con cui la banca chiama lo stipendio arriva gia'
            // puntata su quella del profilo invece che da scegliere: sono la
            // stessa cosa, e lasciarle separate rompe il calcolo del risparmio.
            // Resta una proposta, visibile nel menu e modificabile.
            UUID suggested = salaryResolver.looksLikeSalary(row.bankCategory(), type) ? salaryCategoryId : null;
            unmapped.put(key, new BankCategoryMappingDto(
                    bankCategoryLabel(row.bankCategory()), type, suggested, false, 1, sample));
        } else {
            unmapped.put(key, new BankCategoryMappingDto(
                    existing.bankCategory(), existing.transactionType(), existing.categoryId(), false,
                    existing.rowCount() + 1, existing.sampleDescription()));
        }
    }

    /**
     * La provvisoria di cui la riga contabilizzata è la versione definitiva: stesso importo,
     * data vicina e lo stesso esercente.
     *
     * <p>Il nome conta. Con il solo importo, due spese diverse da 10 € lo stesso giorno (la
     * metro e un distributore) avevano due provvisorie candidate ciascuna, finivano entrambe
     * fra quelle "da controllare" e spuntarle aggiungeva una riga accanto alla provvisoria,
     * che restava: lo stesso movimento contato due volte.
     *
     * <p>Il nome della provvisoria è quasi sempre l'inizio di quello definitivo ("Yuan Srl"
     * → "Yuan Srl Via Ettore Vernazz"), ma nei pagamenti all'estero la banca non lo scrive
     * ("Pagamento Effettuato Su Pos Estero"): una provvisoria così si abbina a qualunque
     * nome, dopo quelle che lo nominano. Una provvisoria con un altro nome è un'altra spesa,
     * anche se costa uguale.
     *
     * <p>Fra più candidate valide si prende la più vicina per data. Se sono gemelle (stesso
     * nome, stesso importo, come due caffè in due giorni di fila) la scelta non cambia il
     * risultato: la definitiva ne riscrive data e descrizione, e ogni riga del file si prende
     * la sua.
     */
    private Optional<Transaction> findProvisionalMatch(
            List<Transaction> provisional, Set<UUID> claimed, LocalDate date, BigDecimal amount,
            TransactionType type, String rowText) {
        return provisional.stream()
                .filter(t -> !claimed.contains(t.getId()))
                .filter(t -> t.getType() == type)
                .filter(t -> t.getAmount().compareTo(amount) == 0)
                .filter(t -> Math.abs(ChronoUnit.DAYS.between(t.getOccurredOn(), date)) <= PROVISIONAL_MATCH_DAYS)
                .filter(t -> namesMerchant(t) ? BankDescriptions.mentions(rowText, t.getDescription()) : true)
                .min(Comparator
                        .comparing((Transaction t) -> namesMerchant(t) ? 0 : 1)
                        .thenComparing(t -> Math.abs(ChronoUnit.DAYS.between(t.getOccurredOn(), date)))
                        .thenComparing(Transaction::getOccurredOn));
    }

    private static boolean namesMerchant(Transaction provisional) {
        return !BankDescriptions.namesNoMerchant(provisional.getDescription());
    }

    // La versione gia' contabilizzata di un movimento che nel file e' ancora
    // provvisorio: stesso importo, data vicina, e in archivio ci e' arrivata da
    // un import (le scritte a mano le guarda findManualDuplicate).
    private Optional<Transaction> settledVersion(
            List<Transaction> inRange, LocalDate date, BigDecimal amount, TransactionType type) {
        return inRange.stream()
                .filter(t -> t.getImportFingerprint() != null)
                .filter(t -> !Boolean.TRUE.equals(t.getImportProvisional()))
                .filter(t -> t.getType() == type)
                .filter(t -> t.getAmount().compareTo(amount) == 0)
                .filter(t -> Math.abs(ChronoUnit.DAYS.between(t.getOccurredOn(), date)) <= PROVISIONAL_MATCH_DAYS)
                .findFirst();
    }

    private Optional<Transaction> findManualDuplicate(
            List<Transaction> inRange, LocalDate date, BigDecimal amount, TransactionType type) {
        return inRange.stream()
                .filter(t -> t.getImportFingerprint() == null)
                // Le transazioni generate da una regola non sono scritte a mano: le guarda
                // findRecurringConflict, che lo dice nel messaggio. Da quando sono datate
                // alla scadenza reale cadono spesso lo stesso giorno e con lo stesso
                // importo della riga della banca, e questo controllo — che viene prima —
                // le avrebbe chiamate "scritte a mano".
                .filter(t -> t.getRecurringTransaction() == null)
                .filter(t -> t.getType() == type)
                .filter(t -> t.getOccurredOn().equals(date))
                .filter(t -> t.getAmount().compareTo(amount) == 0)
                .findFirst();
    }

    /**
     * L'occorrenza di cui una riga prende il posto: una transazione già generata (da una
     * regola o da un promemoria), oppure la regola o il promemoria che non l'hanno ancora
     * generata. Uno solo dei tre è valorizzato.
     */
    private record RecurringOccurrence(Transaction generated, RecurringTransaction rule, ExpenseReminder reminder) {
    }

    /**
     * La riga della banca è la spesa fissa di un promemoria, e ne prende il posto.
     *
     * <p>Il promemoria registra la sua spesa il primo del mese, come segnaposto per il
     * mese, e la banca la addebita il giorno vero — il condominio il 15. La finestra di
     * pochi giorni delle regole non li accosterebbe mai, e la riga entrava come nuova
     * accanto al segnaposto: la stessa spesa due volte. Qui la chiave è il mese di
     * calendario, la stessa con cui il job decide se il promemoria è già stato generato.
     * Come per le regole serve la stessa categoria, e allora l'importo non conta.
     *
     * <p>Prima il segnaposto già registrato, che la riga riscrive. Poi il promemoria che
     * non l'ha ancora registrato per quel mese (creato a metà mese: il job passa solo il
     * primo): la riga entra legata a lui, così la previsione smette di contarlo e il job
     * non lo genera.
     */
    private RecurringOccurrence findReminderOccurrence(
            List<Transaction> inRange, List<ExpenseReminder> reminders, Set<UUID> claimed,
            LocalDate date, BigDecimal amount, TransactionType type, UUID rowCategoryId) {
        if (rowCategoryId == null || type != TransactionType.EXPENSE) return null;
        YearMonth month = YearMonth.from(date);

        Optional<Transaction> placeholder = inRange.stream()
                .filter(t -> t.getExpenseReminder() != null)
                .filter(t -> t.getImportFingerprint() == null)
                .filter(t -> !claimed.contains(t.getId()))
                .filter(t -> rowCategoryId.equals(t.getCategory().getId()))
                .filter(t -> YearMonth.from(t.getOccurredOn()).equals(month))
                .min(Comparator.comparing(t -> t.getAmount().subtract(amount).abs()));
        if (placeholder.isPresent()) {
            return new RecurringOccurrence(placeholder.get(), null, null);
        }

        return reminders.stream()
                .filter(r -> !claimed.contains(r.getId()))
                .filter(r -> r.getCategory() != null && rowCategoryId.equals(r.getCategory().getId()))
                .filter(r -> YearMonth.from(r.getNextDueDate()).equals(month))
                // Già qualcosa legato a lui in quel mese (anche una riga importata prima):
                // allora il mese è coperto, e questa riga è un'altra spesa.
                .filter(r -> inRange.stream().noneMatch(t -> t.getExpenseReminder() != null
                        && t.getExpenseReminder().getId().equals(r.getId())
                        && YearMonth.from(t.getOccurredOn()).equals(month)))
                .findFirst()
                .map(r -> new RecurringOccurrence(null, null, r))
                .orElse(null);
    }

    /**
     * La riga della banca è l'occorrenza di una regola ricorrente, e ne prende il posto.
     *
     * <p>Serve la <em>stessa categoria</em> della regola, e una data a pochi giorni dalla
     * sua scadenza: insieme sono un indizio forte, e allora l'importo non conta. È il
     * caso dello stipendio con il bonus — la regola dice 1.800, la banca accredita
     * 2.300 — che con un confronto sull'importo entrava come nuovo e si sommava alla
     * transazione della regola: due stipendi. Con indizi più deboli (categoria diversa
     * o sconosciuta) la riga non sostituisce niente da sola: findRecurringConflict la
     * segnala, e decide l'utente.
     *
     * <p>Prima le transazioni già generate dalla regola e non ancora sostituite (senza
     * impronta della banca): la riga le riscrive. Poi le regole non ancora scadute — lo
     * stipendio pagato il venerdì prima di un 27 di domenica: la riga entra al posto
     * dell'occorrenza, e la regola passa alla scadenza dopo. Fra più candidati, quello
     * con l'importo più vicino.
     *
     * <p>A distinguere lo stipendio da un'altra entrata nella stessa categoria è la data,
     * non l'importo: la tredicesima vale quasi quanto lo stipendio, e il mese del bonus lo
     * stipendio vale di più. Fuori dalla finestra la riga si somma; dentro, se la banca la
     * chiama tredicesima, si somma lo stesso (vedi BankDescriptions.namesExtraMonthlyPay).
     */
    private RecurringOccurrence findRecurringOccurrence(
            List<Transaction> inRange, List<RecurringTransaction> rules, Set<UUID> claimed,
            LocalDate date, BigDecimal amount, TransactionType type, UUID rowCategoryId) {
        if (rowCategoryId == null) return null;

        Optional<Transaction> generated = inRange.stream()
                .filter(t -> t.getRecurringTransaction() != null)
                .filter(t -> t.getImportFingerprint() == null)
                .filter(t -> !claimed.contains(t.getId()))
                .filter(t -> t.getType() == type)
                .filter(t -> rowCategoryId.equals(t.getCategory().getId()))
                .filter(t -> Math.abs(ChronoUnit.DAYS.between(t.getOccurredOn(), date)) <= RECURRING_MATCH_DAYS)
                .min(Comparator.comparing(t -> t.getAmount().subtract(amount).abs()));
        if (generated.isPresent()) {
            return new RecurringOccurrence(generated.get(), null, null);
        }

        CategoryType categoryType = type == TransactionType.EXPENSE ? CategoryType.EXPENSE : CategoryType.INCOME;
        return rules.stream()
                .filter(r -> !claimed.contains(r.getId()))
                .filter(r -> r.getCategory().getType() == categoryType)
                .filter(r -> rowCategoryId.equals(r.getCategory().getId()))
                .filter(r -> Math.abs(ChronoUnit.DAYS.between(r.getNextDueDate(), date)) <= RECURRING_MATCH_DAYS)
                .min(Comparator.comparing(r -> r.getDefaultAmount().subtract(amount).abs()))
                .map(r -> new RecurringOccurrence(null, r, null))
                .orElse(null);
    }

    // Il rischio di contare due volte non nasce dall'esistere di una regola, ma
    // dalla transazione che la regola genera. Quindi si cerca prima quella; e in
    // mancanza, una regola cha sta per generarla. Guardare solo l'importo dentro
    // il periodo di validita' non basta: una regola mensile e' attiva tutti i
    // giorni dell'anno, e finirebbe per accostarsi a qualsiasi spesa di importo
    // simile (un bonifico da 87 euro alla "Bolletta luce" da 95).
    private String findRecurringConflict(
            List<Transaction> inRange, List<RecurringTransaction> rules,
            LocalDate date, BigDecimal amount, TransactionType type, UUID rowCategoryId, String rowText) {
        Optional<Transaction> generated = inRange.stream()
                .filter(t -> t.getRecurringTransaction() != null)
                .filter(t -> t.getType() == type)
                .filter(t -> Math.abs(ChronoUnit.DAYS.between(t.getOccurredOn(), date)) <= RECURRING_MATCH_DAYS)
                .filter(t -> looksLikeRecurring(amount, rowCategoryId, rowText,
                        t.getAmount(), t.getCategory().getId(), t.getRecurringTransaction().getName()))
                .findFirst();
        if (generated.isPresent()) {
            return "L'app l'ha già generata da una regola ricorrente: " + describeTransaction(generated.get());
        }

        // La spesa fissa di un promemoria, registrata il primo del mese: la stessa
        // chiave di findReminderOccurrence (il mese), ma con indizi deboli — categoria
        // diversa o sconosciuta — non la si sostituisce da soli: la si segnala.
        Optional<Transaction> reminderPlaceholder = inRange.stream()
                .filter(t -> t.getExpenseReminder() != null)
                .filter(t -> t.getType() == type)
                .filter(t -> YearMonth.from(t.getOccurredOn()).equals(YearMonth.from(date)))
                .filter(t -> looksLikeRecurring(amount, rowCategoryId, rowText,
                        t.getAmount(), t.getCategory().getId(), t.getExpenseReminder().getName()))
                .findFirst();
        if (reminderPlaceholder.isPresent()) {
            return "Il promemoria ha già registrato questa spesa fissa: " + describeTransaction(reminderPlaceholder.get());
        }

        CategoryType categoryType = type == TransactionType.EXPENSE ? CategoryType.EXPENSE : CategoryType.INCOME;
        return rules.stream()
                .filter(r -> r.getCategory().getType() == categoryType)
                .filter(r -> Math.abs(ChronoUnit.DAYS.between(r.getNextDueDate(), date)) <= RECURRING_MATCH_DAYS)
                .filter(r -> looksLikeRecurring(amount, rowCategoryId, rowText,
                        r.getDefaultAmount(), r.getCategory().getId(), r.getName()))
                .findFirst()
                .map(r -> "Sta per generarla la regola ricorrente " + r.getName() + " · "
                        + euros(r.getDefaultAmount()) + " del " + DAY_FORMAT.format(r.getNextDueDate()))
                .orElse(null);
    }

    /**
     * Se una riga somiglia abbastanza a una ricorrente da poter essere la stessa spesa.
     *
     * <p>Con la stessa categoria della regola, o con la riga ancora senza categoria,
     * basta un importo entro il 20%: è il caso delle bollette, che variano di mese in mese.
     *
     * <p>Con una categoria <em>diversa</em> l'importo da solo non dice niente: su cifre
     * piccole, in una settimana, mezzo scaffale del supermercato costa quanto un
     * abbonamento. Venivano segnalate come possibili doppioni una spesa Coop da 10,35 €
     * accanto ad Apple TV da 9,99 € (lo stesso giorno: la data esatta non l'avrebbe
     * evitato), un pranzo da 11,50 € accanto a Disney+ da 10,99 €, e Iliad da 9,99 €
     * accanto ad Apple TV da 9,99 € — importo identico, ed erano comunque due spese
     * diverse. Una tolleranza ridotta (5%) e prima ancora l'importo identico non
     * bastavano. Il segnale che distingue è il nome: serve che la descrizione della banca
     * contenga il nome della regola o del promemoria ("ILIAD MANDATO…" per "Iliad Casa").
     */
    private boolean looksLikeRecurring(BigDecimal amount, UUID rowCategoryId, String rowText,
                                       BigDecimal reference, UUID recurringCategoryId, String recurringName) {
        if (rowCategoryId != null && !rowCategoryId.equals(recurringCategoryId)) {
            return BankDescriptions.mentions(rowText, recurringName)
                    && withinTolerance(amount, reference, RECURRING_TOLERANCE);
        }
        return withinTolerance(amount, reference, RECURRING_TOLERANCE);
    }

    private boolean withinTolerance(BigDecimal amount, BigDecimal reference, BigDecimal tolerance) {
        if (reference == null || reference.signum() == 0) return false;
        return amount.subtract(reference).abs().compareTo(reference.multiply(tolerance)) <= 0;
    }

    private boolean matchesExclusion(BankStatementRow row, List<BankImportExclusion> exclusions) {
        String text = row.searchableText().toUpperCase(Locale.ITALIAN);
        return exclusions.stream().anyMatch(e -> text.contains(e.getPattern().toUpperCase(Locale.ITALIAN)));
    }

    // I testi delle righe "da controllare" li legge l'utente: date e importi all'italiana
    // (prima "2026-11-20" e "4.50 €", D10 del test end-to-end del 13/11/2026).
    private static final DateTimeFormatter DAY_FORMAT = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter MONTH_FORMAT = DateTimeFormatter.ofPattern("MM/yyyy");

    private static String euros(BigDecimal amount) {
        NumberFormat format = NumberFormat.getNumberInstance(Locale.ITALY);
        format.setMinimumFractionDigits(2);
        format.setMaximumFractionDigits(2);
        return format.format(amount) + " €";
    }

    private String describeTransaction(Transaction transaction) {
        return DAY_FORMAT.format(transaction.getOccurredOn()) + " · " + euros(transaction.getAmount()) + " · "
                + (transaction.getDescription() == null ? "(senza descrizione)" : transaction.getDescription());
    }

    // La banca lascia spazi in coda alle intestazioni e non e' coerente sulle
    // maiuscole: senza normalizzare, la stessa categoria genererebbe due
    // mappature diverse fra un export e l'altro.
    static String bankCategoryLabel(String bankCategory) {
        return bankCategory == null || bankCategory.isBlank() ? "(senza categoria)" : bankCategory.trim();
    }

    static String mappingKey(String bankCategory, TransactionType type) {
        return bankCategoryLabel(bankCategory).toLowerCase(Locale.ITALIAN) + "|" + type;
    }

    private BankImportSummary summarize(
            List<BankImportRowPreview> rows, int unmappedCount, LocalDate first, LocalDate last) {
        Map<BankImportOutcome, Long> byOutcome = rows.stream()
                .collect(Collectors.groupingBy(BankImportRowPreview::outcome, Collectors.counting()));
        return new BankImportSummary(
                rows.size(), first, last,
                count(byOutcome, BankImportOutcome.NUOVA),
                count(byOutcome, BankImportOutcome.GIA_IMPORTATA),
                // Le sostituzioni di una ricorrente aggiornano anche loro qualcosa che
                // c'è già (o che la regola avrebbe creato): stanno nello stesso conto.
                count(byOutcome, BankImportOutcome.AGGIORNA_PROVVISORIA)
                        + count(byOutcome, BankImportOutcome.SOSTITUISCE_RICORRENTE),
                count(byOutcome, BankImportOutcome.SOSPETTO_MANUALE),
                count(byOutcome, BankImportOutcome.SOSPETTO_RICORRENTE),
                count(byOutcome, BankImportOutcome.ESCLUSA),
                unmappedCount);
    }

    private int count(Map<BankImportOutcome, Long> counts, BankImportOutcome outcome) {
        return counts.getOrDefault(outcome, 0L).intValue();
    }
}
