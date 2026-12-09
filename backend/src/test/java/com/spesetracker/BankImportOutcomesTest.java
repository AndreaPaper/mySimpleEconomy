package com.spesetracker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.spesetracker.job.ExpenseReminderGenerationService;
import com.spesetracker.support.AbstractIntegrationTest;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * La cascata di classificazione dell'import bancario.
 *
 * <p>Il motivo per cui questa classe esiste: fino a ieri <strong>tre dei sei esiti non venivano
 * prodotti da nessun test</strong>. {@code ESCLUSA}, {@code SOSPETTO_MANUALE} e
 * {@code SOSPETTO_RICORRENTE} sono esattamente i casi in cui l'app si ferma e chiede invece di
 * decidere da sola — cioè le uniche difese contro un doppione che entra in archivio senza che
 * nessuno se ne accorga. Erano tutte al buio.
 *
 * <p>Lo smoke test esistente copre il percorso felice (nuova → già importata → riabbinata);
 * qui si prova quello che succede quando qualcosa non torna.
 */
class BankImportOutcomesTest extends AbstractIntegrationTest {

    @Autowired
    private ExpenseReminderGenerationService reminderGeneration;

    // Nel futuro di proposito: creare una regola ricorrente con scadenza passata la fa
    // recuperare subito (create -> processDueRule), e la scadenza scapperebbe via dalla
    // finestra di confronto prima ancora che il test cominci.
    private static final LocalDate DATA = LocalDate.now().plusDays(10);
    private static final java.time.format.DateTimeFormatter GIORNO =
            java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");

    /** Una riga dell'estratto conto, con quel poco che serve a costruirla. */
    private record Movimento(LocalDate data, String operazione, String dettagli, boolean contabilizzato,
                             String categoriaBanca, double importo) {
    }

    private Movimento spesa(double importo) {
        return new Movimento(DATA, "Farmacia Economica", "FARMACIA ECONOMICA Carta n.5397",
                true, "Salute", -importo);
    }

    // ------------------------------------------------------------------
    // ESCLUSA
    // ------------------------------------------------------------------

    /**
     * La mappatura "non importare": si sceglie una volta che una categoria della banca non
     * interessa (i giroconti fra conti propri, per esempio) e da lì in poi quelle righe restano
     * fuori da sole.
     */
    @Test
    void unaCategoriaMappataANonImportareEsclueLeSueRighe() throws Exception {
        String token = api.registerAndLogin();
        byte[] file = workbook(List.of(spesa(57.40)));

        // Primo giro: si salva la mappatura con doNotImport, senza righe da importare.
        ArrayNode mappature = objectMapper.createArrayNode();
        ObjectNode m = mappature.addObject();
        m.put("bankCategory", "Salute");
        m.put("transactionType", "EXPENSE");
        m.putNull("categoryId");
        m.put("doNotImport", true);
        m.put("rowCount", 1);
        m.putNull("sampleDescription");
        commit(token, objectMapper.createArrayNode(), mappature, objectMapper.createArrayNode());

        JsonNode preview = analyze(token, file);

        assertThat(esiti(preview)).containsExactly("ESCLUSA");
    }

    /**
     * L'esclusione per testo, e con essa tutto il giro che non era mai stato percorso:
     * proposta → salvata al commit → applicata all'analisi successiva. Prima di questo test
     * {@code saveExclusions} non veniva <em>mai</em> eseguita.
     */
    @Test
    void unEsclusionePerTestoVieneSalvataEApplicataAlGiroDopo() throws Exception {
        String token = api.registerAndLogin();
        byte[] file = workbook(List.of(spesa(57.40)));

        ArrayNode esclusioni = objectMapper.createArrayNode();
        ObjectNode e = esclusioni.addObject();
        e.put("pattern", "FARMACIA");
        e.putNull("note");
        commit(token, objectMapper.createArrayNode(), objectMapper.createArrayNode(), esclusioni);

        JsonNode preview = analyze(token, file);

        assertThat(esiti(preview)).containsExactly("ESCLUSA");
    }

    // ------------------------------------------------------------------
    // Le corrispondenze restano da un import all'altro
    // ------------------------------------------------------------------

    /**
     * Ogni import cancellava le corrispondenze decise in quelli precedenti. Il frontend
     * manda solo le categorie della banca che l'analisi non conosceva ancora, e il
     * salvataggio buttava via tutto il resto: l'app tornava a chiedere categorie a cui
     * si era già risposto. Qui due import decidono due categorie della banca diverse, e
     * la prima deve esserci ancora dopo la seconda.
     */
    @Test
    void leCorrispondenzeDiUnImportRestanoDopoQuelloSuccessivo() throws Exception {
        String token = api.registerAndLogin();
        String salute = api.createExpenseCategory(token);
        String spesa = api.createExpenseCategory(token);
        mappa(token, "Salute", salute);
        mappa(token, "Supermercato", spesa);

        JsonNode preview = analyze(token, workbook(List.of(spesa(57.40))));

        assertThat(preview.get("unmappedCategories")).isEmpty();
        assertThat(preview.get("rows").get(0).get("categoryId").asText()).isEqualTo(salute);
    }

    /**
     * Decisa di nuovo, una corrispondenza si aggiorna invece di aggiungersi: c'è un
     * vincolo di unicità su (utente, banca, categoria della banca, tipo), e un secondo
     * inserimento farebbe fallire l'intero import.
     */
    @Test
    void unaCorrispondenzaDecisaDiNuovoSiAggiorna() throws Exception {
        String token = api.registerAndLogin();
        String prima = api.createExpenseCategory(token);
        String dopo = api.createExpenseCategory(token);
        mappa(token, "Salute", prima);
        mappa(token, "Salute", dopo);

        JsonNode preview = analyze(token, workbook(List.of(spesa(57.40))));

        assertThat(preview.get("rows").get(0).get("categoryId").asText()).isEqualTo(dopo);
    }

    // ------------------------------------------------------------------
    // SOSPETTO_MANUALE
    // ------------------------------------------------------------------

    /**
     * La spesa già scritta a mano. Senza questo controllo l'import la riscriverebbe, e l'utente
     * si ritroverebbe la stessa uscita due volte — con il saldo sbagliato e nessuna indicazione
     * su quale delle due cancellare.
     */
    @Test
    void unaSpesaGiaScrittaAManoDiventaSospetta() throws Exception {
        String token = api.registerAndLogin();
        String categoria = api.createExpenseCategory(token);
        api.createTransaction(token, categoria, DATA, "57.40", "EXPENSE");

        JsonNode preview = analyze(token, workbook(List.of(spesa(57.40))));

        assertThat(esiti(preview)).containsExactly("SOSPETTO_MANUALE");
        assertThat(preview.get("rows").get(0).get("conflictDescription").asText())
                .contains("Già presente, scritta a mano: " + GIORNO.format(DATA) + " · 57,40 €");
    }

    // ------------------------------------------------------------------
    // AGGIORNA_PROVVISORIA: quale provvisoria è diventata definitiva
    // ------------------------------------------------------------------

    /**
     * Il caso dell'1/12/2026 a Berlino: la metro e un distributore, 10 € ciascuno, lo stesso
     * giorno. All'estero la banca scrive le provvisorie senza il nome del negozio, quindi in
     * archivio c'erano due "Pagamento Effettuato Su Pos Estero" da 10 €. Ciascuna riga
     * definitiva ne aveva due candidate, finivano entrambe "da controllare", e spuntarle
     * aggiungeva una riga accanto alla provvisoria: ogni spesa contata due volte. Ora ogni
     * riga si prende la sua provvisoria, e alla fine le spese sono due.
     */
    @Test
    void dueSpeseConLoStessoImportoPrendonoCiascunaUnaProvvisoriaEstera() throws Exception {
        String token = api.registerAndLogin();
        importaTutto(token, workbook(List.of(
                new Movimento(DATA, "Pagamento Effettuato Su Pos Estero", "Ore 0912", false, "Trasporti", -10),
                new Movimento(DATA, "Pagamento Effettuato Su Pos Estero", "Ore 1430", false, "Trasporti", -10))));

        JsonNode preview = analyze(token, workbook(List.of(
                new Movimento(DATA, "SBahn Berlin Automat Berlin", "SBAHN", true, "Trasporti", -10),
                new Movimento(DATA, "Tbn Vending Gmbh Zossen", "TBN VENDING", true, "Trasporti", -10))));

        assertThat(esiti(preview)).containsExactly("AGGIORNA_PROVVISORIA", "AGGIORNA_PROVVISORIA");
        assertThat(preview.get("rows").get(0).get("matchedTransactionId").asText())
                .isNotEqualTo(preview.get("rows").get(1).get("matchedTransactionId").asText());

        String categoria = api.createExpenseCategory(token);
        commit(token, righeDaImportare(preview, categoria),
                objectMapper.createArrayNode(), objectMapper.createArrayNode());
        assertThat(descrizioni(api.listTransactions(token)))
                .containsExactlyInAnyOrder("SBahn Berlin Automat Berlin", "Tbn Vending Gmbh Zossen");
    }

    /**
     * Due provvisorie gemelle, come due caffè allo stesso bar in due giorni di fila: stesso
     * nome, stesso importo. Le righe definitive le prendono una ciascuna, ognuna quella del
     * suo giorno, invece di fermarsi a chiedere quale sia quale.
     */
    @Test
    void dueProvvisorieGemelleVengonoAbbinateUnaPerRiga() throws Exception {
        String token = api.registerAndLogin();
        importaTutto(token, workbook(List.of(
                new Movimento(DATA, "Pagamento Pos", "Panificio Sanso'", false, "Bar", -1.10),
                new Movimento(DATA.plusDays(1), "Pagamento Pos", "Panificio Sanso'", false, "Bar", -1.10))));
        String delPrimoGiorno = idDelGiorno(api.listTransactions(token), DATA);

        JsonNode preview = analyze(token, workbook(List.of(
                new Movimento(DATA.plusDays(1), "Panificio Sanso' Via Fiesch", "PANIFICIO", true, "Bar", -1.10),
                new Movimento(DATA, "Panificio Sanso' Via Fiesch", "PANIFICIO", true, "Bar", -1.10))));

        assertThat(esiti(preview)).containsExactly("AGGIORNA_PROVVISORIA", "AGGIORNA_PROVVISORIA");
        assertThat(preview.get("rows").get(1).get("matchedTransactionId").asText()).isEqualTo(delPrimoGiorno);
    }

    /**
     * Stesso importo, data vicina, ma un altro negozio: è un'altra spesa. La riga entra come
     * nuova e la provvisoria resta ad aspettare la sua versione definitiva.
     */
    @Test
    void unaProvvisoriaConUnAltroNomeNonVieneRiscritta() throws Exception {
        String token = api.registerAndLogin();
        importaTutto(token, workbook(List.of(
                new Movimento(DATA, "Pagamento Pos", "Yuan Srl", false, "Ristoranti", -10))));

        JsonNode preview = analyze(token, workbook(List.of(
                new Movimento(DATA, "Coop Genova Gastaldi Genova", "COOP", true, "Supermercato", -10))));

        assertThat(esiti(preview)).containsExactly("NUOVA");
    }

    /**
     * Quando ci sono sia la provvisoria che nomina il negozio sia una estera senza nome, la
     * riga prende quella col nome, anche se l'altra è più vicina per data: l'estera resta
     * per la spesa a cui appartiene davvero.
     */
    @Test
    void laProvvisoriaColNomeVincePrimaDiQuellaEstera() throws Exception {
        String token = api.registerAndLogin();
        importaTutto(token, workbook(List.of(
                new Movimento(DATA, "Pagamento Effettuato Su Pos Estero", "Ore 0912", false, "Ristoranti", -10),
                new Movimento(DATA.plusDays(2), "Pagamento Pos", "Yuan Srl", false, "Ristoranti", -10))));
        String yuan = idDelGiorno(api.listTransactions(token), DATA.plusDays(2));

        JsonNode preview = analyze(token, workbook(List.of(
                new Movimento(DATA, "Yuan Srl Via Ettore Vernazz", "YUAN", true, "Ristoranti", -10))));

        assertThat(esiti(preview)).containsExactly("AGGIORNA_PROVVISORIA");
        assertThat(preview.get("rows").get(0).get("matchedTransactionId").asText()).isEqualTo(yuan);
    }

    /**
     * L'export vecchio ripassato dopo uno più recente: nel file la riga è ancora provvisoria, ma
     * in archivio c'è già la sua versione definitiva, con un'altra impronta. Senza questo
     * controllo rientrerebbe come nuova, e sarebbe un doppione.
     */
    @Test
    void unExportVecchioNonRientraComeNuovo() throws Exception {
        String token = api.registerAndLogin();
        // Prima si importa la versione definitiva.
        importaTutto(token, workbook(List.of(
                new Movimento(DATA, "Farmacia Economica", "DEFINITIVO", true, "Salute", -57.40))));

        // Poi si ripassa un export più vecchio, dove lo stesso movimento è ancora provvisorio.
        JsonNode preview = analyze(token, workbook(List.of(
                new Movimento(DATA.minusDays(1), "Pagamento Pos", "ANCORA PROVVISORIO", false, "Salute", -57.40))));

        assertThat(esiti(preview)).containsExactly("SOSPETTO_MANUALE");
        assertThat(preview.get("rows").get(0).get("conflictDescription").asText())
                .contains("versione provvisoria di un movimento già definitivo");
    }

    // ------------------------------------------------------------------
    // SOSPETTO_RICORRENTE
    // ------------------------------------------------------------------

    /**
     * La regola ricorrente che sta per generare la stessa spesa. Il confronto è a tolleranza
     * (20%) e su una finestra di pochi giorni: una regola mensile è attiva tutto l'anno, e
     * guardare solo l'importo la farebbe accostare a qualsiasi spesa simile.
     */
    @Test
    void unaRegolaRicorrenteInArrivoRendeLaRigaSospetta() throws Exception {
        String token = api.registerAndLogin();
        String categoria = api.createExpenseCategory(token);
        // Scadenza a due giorni dalla riga, importo entro il 20%.
        creaRicorrente(token, categoria, "Bolletta luce", "60.00", DATA.plusDays(2));

        JsonNode preview = analyze(token, workbook(List.of(spesa(57.40))));

        assertThat(esiti(preview)).containsExactly("SOSPETTO_RICORRENTE");
        assertThat(preview.get("rows").get(0).get("conflictDescription").asText())
                .contains("Sta per generarla la regola ricorrente")
                // Date e importi all'italiana (D10 del test end-to-end del 13/11/2026).
                .contains("60,00 € del " + GIORNO.format(DATA.plusDays(2)));
    }

    /**
     * L'altra metà del conflitto ricorrente, e quella che conta di più: non una
     * regola che <em>sta per</em> generare, ma la transazione che ha <em>già</em>
     * generato. È il caso in cui il doppio conteggio è reale e non ipotetico —
     * la spesa è in archivio due volte se la riga entra — ed era l'unico dei due
     * rami senza test.
     *
     * <p>Serve una data nel passato — le altre prove di questo file usano una
     * data futura — perché una regola genera l'occorrenza solo quando la
     * scadenza è arrivata: alla creazione la regola recupera l'arretrato, e da
     * lì in archivio c'è una transazione legata a una regola.
     *
     * <p>È il caso dello stipendio contato due volte. L'occorrenza generata era
     * retrodatata al primo del mese: lo stipendio del 27 importato dalla banca
     * cadeva a 26 giorni da lei, fuori dalla finestra di cinque, ed entrava come
     * nuovo. Ora è datata alla scadenza reale, e la riga della banca cade di
     * solito lo stesso giorno e con lo stesso importo — che è esattamente quello
     * che questo test riproduce.
     *
     * <p>Lo stesso giorno e lo stesso importo sono anche il caso in cui il
     * controllo del doppione scritto a mano, che viene prima, la chiamava "scritta
     * a mano". Le transazioni generate da una regola ne sono escluse, e l'esito
     * deve dire che è stata una regola.
     */
    @Test
    void unaSpesaGiaGenerataDaUnaRegolaRendeLaRigaSospetta() throws Exception {
        String token = api.registerAndLogin();
        String categoria = api.createExpenseCategory(token);
        // Il 20 del mese scorso: già scaduta, quindi generata alla creazione, e lontana
        // dal primo del mese qualunque sia oggi. Con "tre giorni fa" il test non
        // distingueva le due date nei primi giorni del mese, quando anche il primo
        // cade dentro la finestra di cinque.
        LocalDate scadenza = LocalDate.now().minusMonths(1).withDayOfMonth(20);
        creaRicorrente(token, categoria, "Bolletta luce", "57.40", scadenza);

        JsonNode preview = analyze(token, workbook(List.of(
                new Movimento(scadenza, "Farmacia Economica", "FARMACIA ECONOMICA Carta n.5397",
                        true, "Salute", -57.40))));

        assertThat(esiti(preview)).containsExactly("SOSPETTO_RICORRENTE");
        // Il messaggio distingue i due casi: "l'ha già generata" invece di "sta
        // per generarla". Chi legge deve sapere se la spesa è già in archivio.
        assertThat(preview.get("rows").get(0).get("conflictDescription").asText())
                .contains("già generata da una regola ricorrente");
    }

    /**
     * E il verso opposto, che è ciò che rende utile la tolleranza invece di dannosa: un importo
     * fuori dal 20% non è la stessa spesa, e la riga resta nuova. Senza questo, un bonifico da
     * 87 euro si accosterebbe alla "Bolletta luce" da 95.
     */
    @Test
    void unImportoFuoriTolleranzaNonVieneAccostatoAllaRegola() throws Exception {
        String token = api.registerAndLogin();
        String categoria = api.createExpenseCategory(token);
        creaRicorrente(token, categoria, "Bolletta luce", "150.00", DATA.plusDays(2));

        assertThat(esiti(analyze(token, workbook(List.of(spesa(57.40)))))).containsExactly("NUOVA");
    }

    @Test
    void unaRegolaLontanaNelTempoNonCentraNulla() throws Exception {
        String token = api.registerAndLogin();
        String categoria = api.createExpenseCategory(token);
        // Importo compatibile, ma scadenza fuori dalla finestra di pochi giorni.
        creaRicorrente(token, categoria, "Bolletta luce", "60.00", DATA.plusDays(20));

        assertThat(esiti(analyze(token, workbook(List.of(spesa(57.40)))))).containsExactly("NUOVA");
    }

    // La categoria della riga, quando è già nota e diversa da quella della regola, chiede
    // che la descrizione nomini la regola: l'importo da solo non basta. Il caso segnalato: una spesa da 8,61 € da In's Mercato, categoria
    // Supermercato, accostata all'abbonamento Apple TV da 9,99 € della stessa settimana
    // — dentro il 20%, e con una spesa che con l'abbonamento non c'entra niente.

    private Movimento supermercato(double importo) {
        return new Movimento(DATA, "In's Mercato Spa", "IN'S MERCATO SPA CDC 519 Carta n.5397",
                true, "Supermercato", -importo);
    }

    @Test
    void unaSpesaDiUnAltraCategoriaNonVieneAccostataAUnaRicorrenteSimile() throws Exception {
        String token = api.registerAndLogin();
        String abbonamenti = api.createExpenseCategory(token);
        String spesa = api.createExpenseCategory(token);
        creaRicorrente(token, abbonamenti, "Apple TV", "9.99", DATA.plusDays(5));
        mappa(token, "Supermercato", spesa);

        assertThat(esiti(analyze(token, workbook(List.of(supermercato(8.61)))))).containsExactly("NUOVA");
    }

    /**
     * Con categorie diverse l'importo da solo non basta, nemmeno identico: Iliad da 9,99 €
     * veniva accostato ad Apple TV da 9,99 € di due giorni prima, ed erano due spese
     * diverse. Senza il nome della regola nella descrizione la riga è nuova.
     */
    @Test
    void conCategorieDiverseNemmenoLImportoIdenticoBastaSenzaIlNome() throws Exception {
        String token = api.registerAndLogin();
        String abbonamenti = api.createExpenseCategory(token);
        String utenze = api.createExpenseCategory(token);
        creaRicorrente(token, abbonamenti, "Apple TV", "9.99", DATA.minusDays(2));
        mappa(token, "Utenze", utenze);

        assertThat(esiti(analyze(token, workbook(List.of(new Movimento(DATA,
                "Addebito diretto disposto a favore di ILIAD MANDATO ILIADBD9LDO1", "ILIAD", true, "Utenze", -9.99))))))
                .containsExactly("NUOVA");
    }

    /**
     * Le righe dello screenshot che ha fatto nascere la regola del nome: la Coop lo stesso
     * giorno di Apple TV (una data esatta non l'avrebbe evitata), Ekom e un ristorante a
     * pochi giorni da Disney+, tutte dentro il 5% che la regola precedente tollerava.
     */
    @Test
    void speseQualsiasiDentroLoScartoNonVengonoAccostateAgliAbbonamenti() throws Exception {
        String token = api.registerAndLogin();
        String abbonamenti = api.createExpenseCategory(token);
        String spesa = api.createExpenseCategory(token);
        String ristoranti = api.createExpenseCategory(token);
        creaRicorrente(token, abbonamenti, "Apple TV", "9.99", DATA);
        creaRicorrente(token, abbonamenti, "Disney+", "10.99", DATA.plusDays(3));
        mappa(token, "Supermercato", spesa);
        mappa(token, "Ristoranti", ristoranti);

        JsonNode preview = analyze(token, workbook(List.of(
                new Movimento(DATA, "Coop Genova Gastaldi Genova", "COOP Carta n.5397", true, "Supermercato", -10.35),
                new Movimento(DATA.plusDays(1), "Ekom Via San Martino", "EKOM Carta n.5397", true, "Supermercato", -10.66),
                new Movimento(DATA.plusDays(4), "Ditta Chen Wangwei", "CHEN Carta n.5397", true, "Ristoranti", -11.50))));

        assertThat(esiti(preview)).containsExactly("NUOVA", "NUOVA", "NUOVA");
    }

    /**
     * Il verso opposto, che impedisce alla correzione di diventare un buco: con categorie
     * diverse una riga che nomina la regola viene ancora segnalata, anche con un importo
     * arrotondato nella regola ("Iliad Casa", 20,00 €, contro i 19,99 € veri). La banca
     * può classificare un addebito in una categoria che non è quella della regola.
     */
    @Test
    void conCategorieDiverseUnaRigaCheNominaLaRegolaVieneSegnalata() throws Exception {
        String token = api.registerAndLogin();
        String casa = api.createExpenseCategory(token);
        String utenze = api.createExpenseCategory(token);
        creaRicorrente(token, casa, "Iliad Casa", "20.00", DATA.plusDays(2));
        mappa(token, "Utenze", utenze);

        assertThat(esiti(analyze(token, workbook(List.of(new Movimento(DATA,
                "Addebito diretto disposto a favore di ILIAD MANDATO ILIADASZFW01", "ILIAD", true, "Utenze", -19.99))))))
                .containsExactly("SOSPETTO_RICORRENTE");
    }

    /**
     * Le parole comuni dei nomi non contano: "Iliad Casa" non è nominata da un bar che si
     * chiama "Casa del Caffè", e nemmeno "Apple TV" da qualunque testo che contenga "TV".
     * Altrimenti il nome tornerebbe a combaciare con mezzo estratto conto.
     */
    @Test
    void leParoleComuniDelNomeNonBastano() throws Exception {
        String token = api.registerAndLogin();
        String casa = api.createExpenseCategory(token);
        String bar = api.createExpenseCategory(token);
        creaRicorrente(token, casa, "Iliad Casa", "20.00", DATA.plusDays(1));
        mappa(token, "Ristoranti", bar);

        assertThat(esiti(analyze(token, workbook(List.of(new Movimento(DATA,
                "Casa del Caffe Genova", "CASA DEL CAFFE Carta n.5397", true, "Ristoranti", -19.50))))))
                .containsExactly("NUOVA");
    }

    // Il nome deve aprire una parola: "DISNEYPLUS" nomina "Disney+".
    @Test
    void ilNomeAttaccatoAdAltroTestoVieneRiconosciuto() throws Exception {
        String token = api.registerAndLogin();
        String abbonamenti = api.createExpenseCategory(token);
        String svago = api.createExpenseCategory(token);
        creaRicorrente(token, abbonamenti, "Disney+", "10.99", DATA.plusDays(1));
        mappa(token, "Tempo libero", svago);

        assertThat(esiti(analyze(token, workbook(List.of(new Movimento(DATA,
                "DISNEYPLUS", "DISNEYPLUS Carta n.5397", true, "Tempo libero", -10.99))))))
                .containsExactly("SOSPETTO_RICORRENTE");
    }

    // ------------------------------------------------------------------
    // SOSTITUISCE_RICORRENTE
    //
    // Una riga della banca con la stessa categoria di una regola, a pochi giorni dalla
    // sua scadenza, è l'occorrenza di quella regola: ne prende il posto, qualunque sia
    // l'importo. Prima veniva segnalata (con un importo simile) o entrava come nuova
    // (con un importo diverso, il mese del bonus): in entrambi i casi chi la importava
    // si ritrovava due stipendi.
    // ------------------------------------------------------------------

    /**
     * Con la stessa categoria della regola la riga ne prende il posto anche con un
     * importo simile: è la stessa bolletta. Era SOSPETTO_RICORRENTE, e lasciata non
     * spuntata restava l'importo della regola invece di quello vero.
     */
    @Test
    void conLaStessaCategoriaDellaRegolaLaRigaNePrendeIlPosto() throws Exception {
        String token = api.registerAndLogin();
        String utenze = api.createExpenseCategory(token);
        creaRicorrente(token, utenze, "Bolletta luce", "60.00", DATA.plusDays(2));
        mappa(token, "Salute", utenze);

        assertThat(esiti(analyze(token, workbook(List.of(spesa(57.40))))))
                .containsExactly("SOSTITUISCE_RICORRENTE");
    }

    private Movimento stipendio(LocalDate data, double importo) {
        return new Movimento(data, "Accredito stipendio", "STIPENDIO ACME SPA", true, "Stipendi e pensioni", importo);
    }

    /**
     * Il caso segnalato: lo stipendio già generato dalla regola (1.800) e la riga della
     * banca del giorno dopo con il bonus (2.300, il 28% in più: fuori da qualunque
     * tolleranza). La riga riscrive la transazione della regola, e in archivio resta
     * una sola entrata — con l'importo e la data della banca, e ancora legata alla
     * regola, così la previsione continua a non contarla nella media.
     */
    @Test
    void loStipendioConIlBonusRiscriveQuelloGeneratoDallaRegola() throws Exception {
        String token = api.registerAndLogin();
        String stipendi = api.createIncomeCategory(token);
        LocalDate scadenza = LocalDate.now().minusMonths(1).withDayOfMonth(20);
        creaRicorrente(token, stipendi, "Stipendio", "1800.00", scadenza);
        mappa(token, "Stipendi e pensioni", "INCOME", stipendi);

        JsonNode preview = analyze(token, workbook(List.of(stipendio(scadenza.plusDays(1), 2300.00))));

        assertThat(esiti(preview)).containsExactly("SOSTITUISCE_RICORRENTE");
        assertThat(preview.get("rows").get(0).get("matchedTransactionId").isNull()).isFalse();

        commit(token, righeDaImportare(preview, null), objectMapper.createArrayNode(), objectMapper.createArrayNode());

        List<JsonNode> entrate = new ArrayList<>();
        api.listTransactions(token).forEach(t -> {
            if (t.get("type").asText().equals("INCOME")
                    && !t.get("occurredOn").asText().startsWith(YearMonth.now().toString())) {
                entrate.add(t);
            }
        });
        assertThat(entrate).hasSize(1);
        assertThat(entrate.get(0).get("amount").decimalValue()).isEqualByComparingTo("2300.00");
        assertThat(entrate.get(0).get("occurredOn").asText()).isEqualTo(scadenza.plusDays(1).toString());
        assertThat(entrate.get(0).get("recurringTransactionId").asText()).isNotBlank();
    }

    /**
     * Lo stipendio pagato prima della scadenza (il venerdì, se il 27 è domenica): la
     * regola non l'ha ancora generato, quindi non c'è niente da riscrivere. La riga entra
     * al posto dell'occorrenza e la regola passa al mese dopo: senza, il giorno della
     * scadenza il job ne genererebbe un secondo.
     *
     * <p>E un invio ripetuto (doppio clic, pagina riaperta) non deve né duplicare la riga
     * né far avanzare la regola una seconda volta, saltando lo stipendio del mese dopo.
     */
    @Test
    void loStipendioPagatoPrimaDellaScadenzaPrendeIlPostoDellOccorrenza() throws Exception {
        String token = api.registerAndLogin();
        String stipendi = api.createIncomeCategory(token);
        creaRicorrente(token, stipendi, "Stipendio", "1800.00", DATA.plusDays(2));
        mappa(token, "Stipendi e pensioni", "INCOME", stipendi);

        JsonNode preview = analyze(token, workbook(List.of(stipendio(DATA, 1807.17))));
        assertThat(esiti(preview)).containsExactly("SOSTITUISCE_RICORRENTE");

        ArrayNode righe = righeDaImportare(preview, null);
        commit(token, righe, objectMapper.createArrayNode(), objectMapper.createArrayNode());
        commit(token, righe, objectMapper.createArrayNode(), objectMapper.createArrayNode());

        JsonNode transazioni = api.listTransactions(token);
        assertThat(transazioni).hasSize(1);
        assertThat(transazioni.get(0).get("amount").decimalValue()).isEqualByComparingTo("1807.17");
        assertThat(transazioni.get(0).get("recurringTransactionId").asText()).isNotBlank();

        JsonNode regola = api.json(mockMvc.perform(MockMvcRequestBuilders.get("/api/recurring-transactions")
                        .header("Authorization", "Bearer " + token))
                .andReturn()).get(0);
        assertThat(regola.get("nextDueDate").asText()).isEqualTo(DATA.plusDays(2).plusMonths(1).toString());
    }

    /**
     * Due righe che potrebbero essere la stessa occorrenza: la prende una sola, e
     * l'altra non entra da sola come nuova — chiede. Sono lo stipendio e un secondo
     * accredito nella stessa categoria a pochi giorni; indovinare quale dei due sia
     * l'altra entrata, o un doppione, non spetta all'import.
     */
    @Test
    void unaSecondaRigaPerLaStessaOccorrenzaChiedeInvece() throws Exception {
        String token = api.registerAndLogin();
        String stipendi = api.createIncomeCategory(token);
        LocalDate scadenza = LocalDate.now().minusMonths(1).withDayOfMonth(20);
        creaRicorrente(token, stipendi, "Stipendio", "1800.00", scadenza);
        mappa(token, "Stipendi e pensioni", "INCOME", stipendi);

        JsonNode preview = analyze(token, workbook(List.of(
                stipendio(scadenza, 1800.00),
                stipendio(scadenza.plusDays(1), 1790.00))));

        assertThat(esiti(preview)).containsExactlyInAnyOrder("SOSTITUISCE_RICORRENTE", "SOSPETTO_RICORRENTE");
    }

    // ------------------------------------------------------------------
    // La tredicesima
    //
    // Arriva il 16 di dicembre (il 17 o il 18 se il 16 cade nel fine settimana), con lo
    // stipendio il 27, nella stessa categoria della banca e con un importo quasi uguale.
    // Non deve prendere il posto dello stipendio del mese: si somma. A distinguerle è la
    // data, non l'importo: fuori dai giorni di RECURRING_MATCH_DAYS dalla scadenza la riga
    // è un'entrata in più. E se la banca la chiama tredicesima, lo è comunque.
    // Il percorso è quello vero: lo stipendio configurato nel profilo, che crea la regola,
    // e la categoria della banca non ancora mappata, riconosciuta come stipendio.
    // ------------------------------------------------------------------

    /** Lo stipendio del profilo il 27: la sua regola, con scadenza e categoria. */
    private record Stipendio(LocalDate scadenza, String categoria) {
    }

    private Stipendio stipendioNelProfilo(String token) throws Exception {
        mockMvc.perform(MockMvcRequestBuilders.put("/api/profile")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"salaryDay\":27,\"defaultSalaryAmount\":1800.00}"))
                .andExpect(status().isOk());
        JsonNode regola = regolaDelloStipendio(token);
        return new Stipendio(LocalDate.parse(regola.get("nextDueDate").asText()), regola.get("categoryId").asText());
    }

    private JsonNode regolaDelloStipendio(String token) throws Exception {
        JsonNode regole = api.json(mockMvc.perform(MockMvcRequestBuilders.get("/api/recurring-transactions")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn());
        assertThat(regole).hasSize(1);
        return regole.get(0);
    }

    private Movimento tredicesimaComeStipendio(LocalDate data) {
        // Il caso peggiore: la banca la chiama come lo stipendio, e l'importo è quasi lo stesso.
        return stipendio(data, 1750.00);
    }

    /**
     * Il 16, il 17 e il 18 con lo stipendio il 27: a 11, 10 e 9 giorni dalla scadenza. Ogni
     * riga entra come nuova, già spuntata, e la categoria della banca resta proposta su
     * quella dello stipendio: si somma allo stipendio invece di prenderne il posto.
     */
    @Test
    void laTredicesimaDiMetaDicembreSiSommaAlloStipendio() throws Exception {
        String token = api.registerAndLogin();
        Stipendio stipendio = stipendioNelProfilo(token);

        JsonNode preview = analyze(token, workbook(List.of(
                tredicesimaComeStipendio(stipendio.scadenza().minusDays(11)),
                tredicesimaComeStipendio(stipendio.scadenza().minusDays(10)),
                tredicesimaComeStipendio(stipendio.scadenza().minusDays(9)))));

        assertThat(esiti(preview)).containsExactly("NUOVA", "NUOVA", "NUOVA");
        for (JsonNode row : preview.get("rows")) {
            assertThat(row.get("selectedByDefault").asBoolean()).isTrue();
            assertThat(row.get("matchedRecurringId").isNull()).isTrue();
        }
        assertThat(preview.get("unmappedCategories").get(0).get("categoryId").asText())
                .isEqualTo(stipendio.categoria());
    }

    /** Il confine: a cinque giorni dalla scadenza è lo stipendio, a sei un'altra entrata. */
    @Test
    void lAccreditoDiventaLoStipendioSoloEntroCinqueGiorniDallaScadenza() throws Exception {
        String token = api.registerAndLogin();
        Stipendio stipendio = stipendioNelProfilo(token);

        assertThat(esiti(analyze(token, workbook(List.of(stipendio(stipendio.scadenza().minusDays(5), 1800.00))))))
                .containsExactly("SOSTITUISCE_RICORRENTE");
        assertThat(esiti(analyze(token, workbook(List.of(stipendio(stipendio.scadenza().minusDays(6), 1800.00))))))
                .containsExactly("NUOVA");
    }

    /**
     * Dicembre 2026: tredicesima il 16 e stipendio anticipato al 24 (il 27 è domenica, il
     * 25 Natale), nello stesso file. Lo stipendio prende il posto dell'occorrenza, la
     * tredicesima no. Dopo la conferma ci sono due entrate, e la regola è avanzata una volta
     * sola: per lo stipendio, non per la tredicesima.
     */
    @Test
    void tredicesimaEStipendioNelloStessoFileEntranoEntrambi() throws Exception {
        String token = api.registerAndLogin();
        Stipendio stipendio = stipendioNelProfilo(token);

        JsonNode preview = analyze(token, workbook(List.of(
                tredicesimaComeStipendio(stipendio.scadenza().minusDays(11)),
                stipendio(stipendio.scadenza().minusDays(3), 1800.00))));

        assertThat(esiti(preview)).containsExactly("NUOVA", "SOSTITUISCE_RICORRENTE");

        commit(token, righeDaImportare(preview, stipendio.categoria()),
                objectMapper.createArrayNode(), objectMapper.createArrayNode());

        List<String> entrate = new ArrayList<>();
        api.listTransactions(token).forEach(t -> {
            if (t.get("type").asText().equals("INCOME")) {
                entrate.add(t.get("occurredOn").asText() + " " + t.get("amount").decimalValue().setScale(2).toPlainString()
                        + " " + t.get("categoryId").asText());
            }
        });
        assertThat(entrate).containsExactlyInAnyOrder(
                stipendio.scadenza().minusDays(11) + " 1750.00 " + stipendio.categoria(),
                stipendio.scadenza().minusDays(3) + " 1800.00 " + stipendio.categoria());
        assertThat(regolaDelloStipendio(token).get("nextDueDate").asText())
                .isEqualTo(stipendio.scadenza().plusMonths(1).toString());
    }

    /**
     * Se la banca la chiama tredicesima, si somma anche a due giorni dalla scadenza dello
     * stipendio: né al suo posto né "da controllare". Un "13A" in un indirizzo invece non
     * è una tredicesima, e lì vale la regola di sempre.
     */
    @Test
    void unaRigaCheSiChiamaTredicesimaNonPrendeMaiIlPostoDelloStipendio() throws Exception {
        String token = api.registerAndLogin();
        Stipendio stipendio = stipendioNelProfilo(token);
        LocalDate vicino = stipendio.scadenza().minusDays(2);

        JsonNode tredicesima = analyze(token, workbook(List.of(new Movimento(vicino, "Accredito tredicesima",
                "TREDICESIMA MENSILITA ACME SPA", true, "Stipendi e pensioni", 1750.00))));
        assertThat(esiti(tredicesima)).containsExactly("NUOVA");

        JsonNode indirizzo = analyze(token, workbook(List.of(new Movimento(vicino, "Accredito stipendio",
                "STIPENDIO ACME SPA VIA ROMA 13A", true, "Stipendi e pensioni", 1800.00))));
        assertThat(esiti(indirizzo)).containsExactly("SOSTITUISCE_RICORRENTE");
    }

    // ------------------------------------------------------------------
    // La spesa fissa dei promemoria
    //
    // Il promemoria registra la sua spesa il primo del mese, come segnaposto, e la
    // banca la addebita il giorno vero: il condominio il 15. La finestra di pochi
    // giorni delle regole non li accostava mai, e la riga entrava accanto al
    // segnaposto. La chiave qui è il mese di calendario, quella del job.
    // ------------------------------------------------------------------

    private Movimento condominio(LocalDate data, double importo) {
        return new Movimento(data, "Addebito diretto", "ADDEBITO SDD CONDOMINIO VIA ROMA", true, "Casa", -importo);
    }

    /**
     * Il segnaposto del primo del mese (120 €) e la riga della banca del 15 con un
     * importo diverso (135 €, il conguaglio): la riga lo riscrive, e in archivio resta
     * una sola spesa del condominio per quel mese, con la data e l'importo veri.
     */
    @Test
    void laSpesaFissaDiUnPromemoriaVieneRiscrittaDallaRigaDellaBanca() throws Exception {
        String token = api.registerAndLogin();
        String casa = api.createExpenseCategory(token);
        YearMonth mese = YearMonth.now().minusMonths(1);
        String promemoria = api.createReminder(token, casa, "Condominio", mese.atDay(15), "MONTH", 1, null, null, "120.00");
        reminderGeneration.generateForMonth(UUID.fromString(promemoria), mese);
        mappa(token, "Casa", casa);

        JsonNode preview = analyze(token, workbook(List.of(condominio(mese.atDay(15), 135.00))));

        assertThat(esiti(preview)).containsExactly("SOSTITUISCE_RICORRENTE");
        // Il segnaposto stesso, non il promemoria: il file comincia il 15, e il segnaposto
        // del primo del mese va cercato fuori dalla finestra dei giorni del file.
        assertThat(preview.get("rows").get(0).get("matchedTransactionId").isNull()).isFalse();
        assertThat(preview.get("rows").get(0).get("matchedReminderId").isNull()).isTrue();
        commit(token, righeDaImportare(preview, null), objectMapper.createArrayNode(), objectMapper.createArrayNode());

        List<JsonNode> delMese = new ArrayList<>();
        api.listTransactions(token).forEach(t -> {
            if (t.get("occurredOn").asText().startsWith(mese.toString())) delMese.add(t);
        });
        assertThat(delMese).hasSize(1);
        assertThat(delMese.get(0).get("amount").decimalValue()).isEqualByComparingTo("135.00");
        assertThat(delMese.get(0).get("occurredOn").asText()).isEqualTo(mese.atDay(15).toString());
    }

    /**
     * Il promemoria creato a metà mese non ha ancora registrato niente: il job passa
     * solo il primo. La riga entra legata a lui, e la prova che il legame c'è è il job
     * stesso — passato dopo l'import, non registra una seconda spesa per quel mese.
     * Un invio ripetuto della stessa riga non ne aggiunge un'altra.
     */
    @Test
    void unPromemoriaNonAncoraRegistratoSiLegaAllaRigaEIlJobNonLoRipete() throws Exception {
        String token = api.registerAndLogin();
        String casa = api.createExpenseCategory(token);
        String promemoria = api.createReminder(token, casa, "Condominio", DATA, "MONTH", 1, null, null, "120.00");
        mappa(token, "Casa", casa);

        JsonNode preview = analyze(token, workbook(List.of(condominio(DATA, 120.00))));
        assertThat(esiti(preview)).containsExactly("SOSTITUISCE_RICORRENTE");
        assertThat(preview.get("rows").get(0).get("matchedReminderId").asText()).isEqualTo(promemoria);

        ArrayNode righe = righeDaImportare(preview, null);
        commit(token, righe, objectMapper.createArrayNode(), objectMapper.createArrayNode());
        commit(token, righe, objectMapper.createArrayNode(), objectMapper.createArrayNode());
        reminderGeneration.generateForMonth(UUID.fromString(promemoria), YearMonth.from(DATA));

        assertThat(api.listTransactions(token)).hasSize(1);
    }

    /**
     * Con indizi deboli — categoria diversa, importo vicino — la riga non sostituisce da
     * sola il segnaposto: lo segnala, e decide l'utente. Entrata come nuova sarebbe
     * stata un doppione senza che nessuno lo vedesse.
     */
    @Test
    void conUnAltraCategoriaLaSpesaFissaVieneSoloSegnalata() throws Exception {
        String token = api.registerAndLogin();
        String casa = api.createExpenseCategory(token);
        String altro = api.createExpenseCategory(token);
        YearMonth mese = YearMonth.now().minusMonths(1);
        String promemoria = api.createReminder(token, casa, "Condominio", mese.atDay(15), "MONTH", 1, null, null, "120.00");
        reminderGeneration.generateForMonth(UUID.fromString(promemoria), mese);
        mappa(token, "Casa", altro);

        JsonNode preview = analyze(token, workbook(List.of(condominio(mese.atDay(15), 121.00))));

        assertThat(esiti(preview)).containsExactly("SOSPETTO_RICORRENTE");
        assertThat(preview.get("rows").get(0).get("conflictDescription").asText())
                .contains("promemoria ha già registrato");
    }

    // ------------------------------------------------------------------
    // Le guardie del commit
    // ------------------------------------------------------------------

    /**
     * Il browser può rimandare indietro una riga già importata — un doppio invio, un ritorno
     * sulla pagina. Senza questa guardia il vincolo di unicità sull'impronta farebbe fallire
     * l'intero import, non solo quella riga.
     */
    @Test
    void unaRigaGiaImportataRimandataAlCommitVieneSaltata() throws Exception {
        String token = api.registerAndLogin();
        String categoria = api.createExpenseCategory(token);
        byte[] file = workbook(List.of(spesa(57.40)));
        JsonNode preview = analyze(token, file);
        ArrayNode righe = righeDaImportare(preview, categoria);

        JsonNode primo = commit(token, righe, objectMapper.createArrayNode(), objectMapper.createArrayNode());
        assertThat(primo.get("importate").asInt()).isEqualTo(1);

        // Le stesse righe, rimandate identiche.
        JsonNode secondo = commit(token, righe, objectMapper.createArrayNode(), objectMapper.createArrayNode());

        assertThat(secondo.get("importate").asInt()).isZero();
        assertThat(secondo.get("saltate").asInt()).isEqualTo(1);
        assertThat(api.listTransactions(token)).hasSize(1);
    }

    @Test
    void unaRigaNuovaSenzaCategoriaVieneRifiutata() throws Exception {
        String token = api.registerAndLogin();
        JsonNode preview = analyze(token, workbook(List.of(spesa(57.40))));
        ArrayNode righe = righeDaImportare(preview, null);

        ObjectNode request = objectMapper.createObjectNode();
        request.put("source", "INTESA_SANPAOLO");
        request.set("rows", righe);
        request.set("mappings", objectMapper.createArrayNode());
        request.set("exclusions", objectMapper.createArrayNode());

        mockMvc.perform(MockMvcRequestBuilders.post("/api/import/bank/commit")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    /**
     * La terza guardia contro il doppio invio, l'unica che restava scoperta.
     *
     * <p>Una riga può chiedere di <em>riscrivere</em> una transazione già in
     * archivio, ma solo se quella è ancora segnata come provvisoria. Se non lo è
     * più — perché un invio precedente l'ha già resa definitiva — la riga viene
     * saltata invece di riscriverla una seconda volta. Senza, un doppio clic
     * sul pulsante di conferma sovrascriverebbe una transazione già sistemata,
     * magari corretta a mano nel frattempo.
     */
    @Test
    void unaRigaCheChiedeDiRiscrivereQualcosaDiGiaDefinitivoVieneSaltata() throws Exception {
        String token = api.registerAndLogin();
        String categoria = api.createExpenseCategory(token);
        // Una transazione normale: non è provvisoria, quindi non è riscrivibile.
        String definitiva = api.createTransaction(
                token, categoria, LocalDate.of(2026, 3, 2), "57.40", "EXPENSE");

        JsonNode preview = analyze(token, workbook(List.of(spesa(57.40))));
        ArrayNode righe = righeDaImportare(preview, categoria);
        ((ObjectNode) righe.get(0)).put("updateTransactionId", definitiva);

        JsonNode esito = commit(token, righe, objectMapper.createArrayNode(), objectMapper.createArrayNode());

        assertThat(esito.get("saltate").asInt()).isEqualTo(1);
        assertThat(esito.get("importate").asInt()).isZero();
        // E la transazione di partenza è rimasta com'era.
        assertThat(api.listTransactions(token)).hasSize(1);
    }

    /**
     * Una categoria che non esiste nel corpo del commit dà 400, non 500. Il
     * frontend la manda sempre valida, quindi ci si arriva solo con un id
     * rimasto in una scheda aperta da ore — cioè proprio quando serve un
     * messaggio comprensibile invece di un errore imprevisto.
     */
    @Test
    void unaCategoriaInesistenteNelCommitVieneRifiutata() throws Exception {
        String token = api.registerAndLogin();
        JsonNode preview = analyze(token, workbook(List.of(spesa(57.40))));
        ArrayNode righe = righeDaImportare(preview, "00000000-0000-4000-8000-000000000000");

        ObjectNode request = objectMapper.createObjectNode();
        request.put("source", "INTESA_SANPAOLO");
        request.set("rows", righe);
        request.set("mappings", objectMapper.createArrayNode());
        request.set("exclusions", objectMapper.createArrayNode());

        mockMvc.perform(MockMvcRequestBuilders.post("/api/import/bank/commit")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    // ------------------------------------------------------------------
    // Scorciatoie
    // ------------------------------------------------------------------

    private List<String> esiti(JsonNode preview) {
        List<String> out = new ArrayList<>();
        for (JsonNode row : preview.get("rows")) out.add(row.get("outcome").asText());
        return out;
    }

    private List<String> descrizioni(JsonNode transazioni) {
        List<String> out = new ArrayList<>();
        for (JsonNode t : transazioni) out.add(t.get("description").asText());
        return out;
    }

    private String idDelGiorno(JsonNode transazioni, LocalDate giorno) {
        for (JsonNode t : transazioni) {
            if (t.get("occurredOn").asText().equals(giorno.toString())) return t.get("id").asText();
        }
        throw new IllegalStateException("Nessuna transazione il " + giorno);
    }

    private JsonNode analyze(String token, byte[] file) throws Exception {
        MvcResult result = mockMvc.perform(MockMvcRequestBuilders
                        .multipart("/api/import/bank/analyze")
                        .file(new MockMultipartFile("file", "movimenti.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", file))
                        .param("source", "INTESA_SANPAOLO")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private JsonNode commit(String token, ArrayNode rows, ArrayNode mappings, ArrayNode exclusions) throws Exception {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("source", "INTESA_SANPAOLO");
        request.set("rows", rows);
        request.set("mappings", mappings);
        request.set("exclusions", exclusions);

        MvcResult result = mockMvc.perform(MockMvcRequestBuilders.post("/api/import/bank/commit")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    /** Le righe importabili dell'anteprima, con la categoria indicata (null per ometterla). */
    private ArrayNode righeDaImportare(JsonNode preview, String categoriaId) {
        ArrayNode rows = objectMapper.createArrayNode();
        for (JsonNode row : preview.get("rows")) {
            String outcome = row.get("outcome").asText();
            if (!outcome.equals("NUOVA") && !outcome.equals("AGGIORNA_PROVVISORIA")
                    && !outcome.equals("SOSTITUISCE_RICORRENTE")) continue;
            ObjectNode r = rows.addObject();
            r.put("occurredOn", row.get("occurredOn").asText());
            r.put("rawOperation", row.get("rawOperation").asText());
            r.put("rawDetails", row.get("rawDetails").asText());
            r.put("bankCategory", row.get("bankCategory").asText());
            r.put("amount", row.get("amount").asDouble());
            r.put("type", row.get("type").asText());
            r.put("provisional", row.get("provisional").asBoolean());
            r.put("description", row.get("description").asText());
            if (categoriaId != null) r.put("categoryId", categoriaId);
            else r.set("categoryId", row.get("categoryId"));
            r.set("updateTransactionId", row.get("matchedTransactionId"));
            r.set("recurringTransactionId", row.get("matchedRecurringId"));
            r.set("expenseReminderId", row.get("matchedReminderId"));
        }
        return rows;
    }

    /** Analizza e importa tutto quello che si può, creando una categoria al volo. */
    private void importaTutto(String token, byte[] file) throws Exception {
        String categoria = api.createExpenseCategory(token);
        JsonNode preview = analyze(token, file);
        commit(token, righeDaImportare(preview, categoria),
                objectMapper.createArrayNode(), objectMapper.createArrayNode());
    }

    /** Mappa una categoria della banca su una categoria dell'app, come al commit di un import. */
    private void mappa(String token, String categoriaBanca, String categoriaId) throws Exception {
        mappa(token, categoriaBanca, "EXPENSE", categoriaId);
    }

    private void mappa(String token, String categoriaBanca, String tipo, String categoriaId) throws Exception {
        ArrayNode mappature = objectMapper.createArrayNode();
        ObjectNode m = mappature.addObject();
        m.put("bankCategory", categoriaBanca);
        m.put("transactionType", tipo);
        m.put("categoryId", categoriaId);
        m.put("doNotImport", false);
        m.put("rowCount", 1);
        m.putNull("sampleDescription");
        commit(token, objectMapper.createArrayNode(), mappature, objectMapper.createArrayNode());
    }

    private void creaRicorrente(String token, String categoria, String nome, String importo, LocalDate scadenza)
            throws Exception {
        mockMvc.perform(MockMvcRequestBuilders.post("/api/recurring-transactions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"categoryId":"%s","name":"%s","defaultAmount":%s,"intervalUnit":"MONTH",\
                                "intervalValue":1,"startDate":"%s","nextDueDate":"%s"}
                                """.formatted(categoria, nome, importo, scadenza, scadenza)))
                .andExpect(status().isCreated());
    }

    /** Un estratto conto con le righe indicate, nella forma che il parser si aspetta. */
    private byte[] workbook(List<Movimento> movimenti) throws Exception {
        try (Workbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet("Lista Movimenti");
            CellStyle dateStyle = workbook.createCellStyle();
            dateStyle.setDataFormat(workbook.createDataFormat().getFormat("dd.mm.yyyy"));

            sheet.createRow(0).createCell(1).setCellValue("Conti e Carte:");
            Row header = sheet.createRow(2);
            List<String> columns = List.of("Data", "Operazione", "Dettagli", "Conto o carta",
                    "Contabilizzazione", "Categoria ", "Valuta", "Importo");
            for (int c = 0; c < columns.size(); c++) header.createCell(c).setCellValue(columns.get(c));

            int r = 3;
            for (Movimento m : movimenti) {
                Row row = sheet.createRow(r++);
                row.createCell(0).setCellValue(m.data());
                row.getCell(0).setCellStyle(dateStyle);
                row.createCell(1).setCellValue(m.operazione());
                row.createCell(2).setCellValue(m.dettagli());
                row.createCell(3).setCellValue("Conto 1000/00139572");
                row.createCell(4).setCellValue(m.contabilizzato() ? "SI" : "NO");
                row.createCell(5).setCellValue(m.categoriaBanca());
                row.createCell(6).setCellValue("EUR");
                row.createCell(7).setCellValue(m.importo());
            }
            sheet.createRow(r + 1).createCell(1).setCellValue("Legenda");

            workbook.write(out);
            return out.toByteArray();
        }
    }
}
