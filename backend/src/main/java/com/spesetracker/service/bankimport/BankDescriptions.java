package com.spesetracker.service.bankimport;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

// Da "Operazione" e "Dettagli" a una descrizione leggibile.
//
// La colonna Operazione di solito contiene gia' il nome dell'esercente
// ("Coop Genova Gastaldi Genova") ed e' la scelta migliore. Sui movimenti non
// ancora contabilizzati pero' la banca ci mette il tipo di pagamento
// ("Pagamento Pos") e il nome finisce nei Dettagli: in quel caso si ripiega su
// quelli, ripuliti dai codici di carta e dai riferimenti interni, che
// occuperebbero tutta la riga dell'elenco senza dire niente.
public final class BankDescriptions {

    private static final int MAX_LENGTH = 255;

    // Termini che descrivono il mezzo di pagamento, non chi ha incassato.
    private static final List<String> GENERIC = List.of(
            "pagamento pos",
            "pagamento tramite pos",
            "pagamento su pos",
            "pagamento carta",
            "operazione",
            "movimento");

    private static final List<Pattern> NOISE = List.of(
            // "Carta n.5397 XXXX XXXX XX57" e varianti
            Pattern.compile("(?i)\\bcarta\\s*n?[.\\s]*\\d[\\dxX*\\s]{6,}"),
            Pattern.compile("(?i)\\bmediante\\s+la\\s+carta\\s+[\\dxX*\\s]{6,}"),
            Pattern.compile("(?i)\\babi\\s*\\d+"),
            Pattern.compile("(?i)\\bcod\\.?\\s*(disp\\.?)?\\s*[\\d/]{4,}"),
            Pattern.compile("(?i)\\bmandato\\s+\\S{6,}"),
            Pattern.compile("(?i)\\bbic\\.?\\s*\\S*$"),
            // "Effettuato Il 16/08/2026 Alle Ore 1723 Mediante La Carta ... Presso X"
            Pattern.compile("(?i)\\beffettuato\\s+il\\s+\\d{2}/\\d{2}/\\d{4}\\s+alle\\s+ore\\s+\\d+"),
            Pattern.compile("(?i)\\bpresso\\b"),
            Pattern.compile("(?i)\\bidentific\\.?\\s*univoco\\s+transazione\\s+\\S+"),
            // Codici di riferimento lunghi, senza spazi: non dicono niente a chi legge.
            Pattern.compile("\\b[A-Z0-9]{12,}\\b"));

    private BankDescriptions() {
    }

    public static String describe(String operation, String details) {
        if (isUsable(operation)) {
            return truncate(operation.trim());
        }
        String cleaned = clean(details);
        if (cleaned != null && !cleaned.isBlank()) {
            return truncate(cleaned);
        }
        // Meglio un'etichetta generica che una descrizione vuota: la riga resta
        // comunque riconoscibile da data e importo.
        return truncate(operation != null && !operation.isBlank() ? operation.trim() : "Movimento");
    }

    private static boolean isUsable(String operation) {
        if (operation == null || operation.isBlank()) return false;
        String normalized = operation.toLowerCase(Locale.ITALIAN).trim();
        return GENERIC.stream().noneMatch(normalized::equals);
    }

    private static String clean(String details) {
        if (details == null) return null;
        String out = details;
        for (Pattern pattern : NOISE) {
            out = pattern.matcher(out).replaceAll(" ");
        }
        return out.replaceAll("\\s{2,}", " ").trim();
    }

    // Parole troppo comuni per dire di chi è una spesa: compaiono nei nomi delle regole
    // ("Iliad Casa", "Bolletta luce") e nei testi della banca ("Addebito diretto…"),
    // e farebbero combaciare cose che non c'entrano.
    private static final List<String> COMMON_WORDS = List.of(
            "casa", "spesa", "spese", "pagamento", "addebito", "bonifico", "mensile",
            "abbonamento", "bolletta", "rata", "conto", "carta", "favore", "disposto");

    /**
     * Se il testo della banca nomina una regola o un promemoria: almeno una parola
     * significativa del nome (quattro lettere o più, non fra quelle comuni) apre una
     * parola del testo. "Iliad Casa" in "Addebito diretto a favore di ILIAD MANDATO…"
     * sì, "Disney+" in "DISNEYPLUS" sì; "Apple TV" in "Coop Genova Gastaldi" no, e
     * nemmeno "Coop" in "Ecoop": il nome deve aprire la parola, non stare a metà.
     */
    public static boolean mentions(String bankText, String name) {
        if (bankText == null || name == null) return false;
        List<String> textWords = words(bankText);
        return words(name).stream()
                .filter(w -> w.length() >= 4 && !COMMON_WORDS.contains(w))
                .anyMatch(w -> textWords.stream().anyMatch(t -> t.startsWith(w)));
    }

    // Parole con cui la banca descrive come si è pagato: in una descrizione fatta solo di
    // queste l'esercente manca.
    private static final List<String> PAYMENT_WORDS = List.of(
            "effettuato", "estero", "tramite", "mediante", "operazione", "movimento", "contactless", "online");

    /**
     * Se una descrizione non nomina l'esercente: nessuna parola significativa (quattro
     * lettere o più, non fra quelle comuni né fra quelle del mezzo di pagamento). È il
     * caso dei pagamenti all'estero ancora provvisori, che la banca chiama tutti
     * "Pagamento Effettuato Su Pos Estero" e che {@link #mentions} non abbinerebbe mai.
     */
    public static boolean namesNoMerchant(String description) {
        if (description == null) return true;
        return words(description).stream()
                .noneMatch(w -> w.length() >= 4 && !COMMON_WORDS.contains(w) && !PAYMENT_WORDS.contains(w));
    }

    // Le mensilità aggiuntive: la tredicesima (dicembre) e la quattordicesima (giugno o
    // luglio). Pattern stretti: un "13A" da solo compare negli indirizzi ("Via Roma 13A").
    private static final Pattern EXTRA_MONTHLY_PAY = Pattern.compile(
            "\\btredicesim|\\bquattordicesim|\\b1[34]\\s*(?:a|ma|ª|°|esima)?\\s+mensilit|\\bmensilita\\s+aggiuntiv");

    /**
     * Se il testo della banca dice che l'accredito è una mensilità aggiuntiva. Un accredito
     * così non è mai lo stipendio del mese, anche se arriva nella stessa categoria e vicino
     * alla sua scadenza: si somma, non ne prende il posto.
     */
    public static boolean namesExtraMonthlyPay(String bankText) {
        if (bankText == null) return false;
        String normalized = Normalizer.normalize(bankText.toLowerCase(Locale.ITALIAN), Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "");
        return EXTRA_MONTHLY_PAY.matcher(normalized).find();
    }

    private static List<String> words(String value) {
        return List.of(value.toLowerCase(Locale.ITALIAN).split("[^\\p{L}\\p{N}]+"));
    }

    private static String truncate(String value) {
        return value.length() <= MAX_LENGTH ? value : value.substring(0, MAX_LENGTH);
    }
}
