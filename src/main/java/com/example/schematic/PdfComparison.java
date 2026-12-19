package com.example.schematic;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class PdfComparison {
    private static final double BASE_SCORE_MARGIN = 0.03;
    private static final double UNCERTAIN_SOURCE_SCORE_MARGIN = 0.22;
    private static final double UNCERTAIN_SOURCE_MIN_SHARED_WEIGHT = 2.1;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern DEVICE_TAG = Pattern.compile("(?<![A-Z0-9])(\\d{1,3}[A-Z]{1,4}\\d{1,3})(?![A-Z0-9])");
    private static final Set<String> NON_DEVICE_LETTERS = Set.of("X", "V", "A", "W");
    private static final Set<String> TITLE_BOILERPLATE = Set.of(
            "modification", "date", "name", "drawn", "checked", "machine", "drawing", "page",
            "unit", "installation", "description", "discription", "omschrijving", "released",
            "revision", "serial", "number", "document", "last", "change", "title", "created",
            "remark", "fryer", "with", "from", "this", "that");
    private static final Pattern MACHINE_KEY = Pattern.compile("\\b([a-z]{1,8}\\d{2,}/\\d{2,}(?:-\\d+)?)\\b");
    private static final String TITLE_DATE = "\\d{1,2}[.\\-/]\\d{1,2}[.\\-/]\\d{2,4}";
    private static final Pattern DRAWN_TITLE = Pattern.compile(
            "drawn " + TITLE_DATE + " [a-z0-9]+ (.+?) machine:");
    private static final Pattern PRE_DRAWN_TITLE = Pattern.compile(
            "(?:discription|description):\\s*unit:\\s*installation:\\s*(?:[a-z]\\s+)?(.+?)\\s+drawn\\s+" + TITLE_DATE);
    private static final Pattern RELEASED_TITLE = Pattern.compile(
            "released: \\d+ (.+?) (?:easyfry|serial number:|document number:)");
    private static final Pattern SIGNAL = Pattern.compile("(?<![a-z0-9.])([a-z][a-z0-9]*\\.\\d+)(?![a-z0-9.])");
    private static final Pattern SIGNAL_RANGE = Pattern.compile(
            "(?<![a-z0-9.])([a-z][a-z0-9]*)\\.(\\d+)-\\1\\.(\\d+)(?![a-z0-9.])");
    private static final Pattern CHANNEL = Pattern.compile(
            "(?i)\\bchannel[ \\t]*:[ \\t]*([a-z][a-z0-9 \\t]*)\\.[ \\t]*(\\d[\\d \\t]*)(?![a-z0-9.])");

    @FunctionalInterface
    interface Analyzer {
        String analyze(String prompt, List<Path> images) throws Exception;
    }

    record Sheet(int number, Path image, String kind, String description, Set<String> tags,
                 Set<String> signals, Set<String> titleTokens, String machine) {}
    record Diagram(int page, String image, String kind, String description) {}
    record Entry(Diagram promis, Diagram eplan, String status, String reason) {}
    record Mapping(List<Diagram> promisPages, List<Diagram> eplanPages, List<Entry> pairs) {}

    interface Listener {
        default void progress(String message) throws Exception {}
        default void credits(long used, long limit, double remainingPercent, boolean unlimited, String resetDate) throws Exception {}
        void mapped(Mapping mapping) throws Exception;
        void compared(Entry entry, String result) throws Exception;
    }

    private PdfComparison() {}

    // Orchestrates mapping, page rendering, visual comparison of matched pairs, and report generation.
    static String compare(Path promis, Path eplan, String systemPrompt, String userPrompt,
                          Analyzer analyzer, Listener listener) throws Exception {
        listener.progress("Classifying page structure and matching diagrams by device tags and signal addresses.");
        Mapping mapping = map(promis, eplan);
        Path mappingFile = promis.getParent().resolve("mapping.json");
        JSON.writeValue(mappingFile.toFile(), mapping);
        mapping = JSON.readValue(mappingFile.toFile(), Mapping.class);
        renderPages(promis, "PROMIS", mapping.promisPages(), listener);
        renderPages(eplan, "EPLAN", mapping.eplanPages(), listener);
        listener.mapped(mapping);

        StringBuilder report = new StringBuilder();
        int compared = 0;
        for (Entry entry : mapping.pairs()) {
            if (!entry.status().equals("matched")) {
                continue;
            }
            Diagram original = entry.promis();
            Diagram target = entry.eplan();
            listener.progress("Comparing PROMIS PDF page " + original.page() + " with EPLAN PDF page " + target.page() + ".");
            String prompt = systemPrompt
                    + "\n\nCompare the two attached rendered PDF pages only. The first is PROMIS PDF page "
                    + original.page() + "; the second is EPLAN PDF page " + target.page() + ". "
                    + "These pages were paired locally using device tags and signal addresses. "
                    + "Additional sheet-title words are used when a sheet has a single device tag. "
                    + "PDF page order does not imply equivalence. Verify visually that they are the same circuit before comparing. "
                    + "If they are not equivalent, or if any important detail is unclear, give a REVIEW verdict. "
                    + "Do not claim to have checked other pages. Pairing note: " + entry.reason()
                    + (userPrompt == null ? "" : "\n\nAdditional user request:\n" + userPrompt);
            String comparison = analyzer.analyze(prompt, List.of(
                    imagePath(promis, original), imagePath(eplan, target)));
            if (comparison == null || comparison.isBlank()) {
                throw new IllegalStateException("The model returned an empty comparison for PROMIS page " + original.page() + ".");
            }
            compared++;
            String section = "### PROMIS PDF page " + original.page() + " / EPLAN PDF page "
                    + target.page() + "\n\n" + comparison.trim() + "\n\n";
            report.append(section);
            listener.compared(entry, section);
        }
        if (compared == 0) {
            report.append("No diagram pairs were compared.\n");
        }
        return report.toString();
    }

    // Reads both PDFs and computes the page-to-page mapping between PROMIS and EPLAN sheets.
    static Mapping map(Path promis, Path eplan) throws IOException {
        return match(readSheets(promis, "PROMIS"), readSheets(eplan, "EPLAN"));
    }

    // Pairs diagram sheets across both PDFs using mutual best-candidate matching and records uncertain/unmatched pages.
    static Mapping match(List<Sheet> promis, List<Sheet> eplan) {
        List<Sheet> promisSchematics = schematics(promis);
        List<Sheet> eplanSchematics = schematics(eplan);
        List<Sheet> eplanDiagrams = diagrams(eplan);
        Weights weights = weights(promisSchematics, eplanSchematics);
        Set<Integer> matchedEplan = new HashSet<>();
        Map<Integer, Entry> confirmed = new HashMap<>();
        Map<Integer, Choice> firstChoices = new HashMap<>();
        List<Sheet> remainingPromis;
        List<Sheet> remainingEplan;
        List<Entry> newlyMatched;
        do {
            remainingPromis = promisSchematics.stream()
                    .filter(page -> !confirmed.containsKey(page.number())).toList();
            remainingEplan = eplanSchematics.stream()
                    .filter(page -> !matchedEplan.contains(page.number())).toList();
            newlyMatched = new ArrayList<>();
            for (Sheet page : remainingPromis) {
                Choice choice = choose(page, remainingEplan, weights, "EPLAN", !page.kind().equals("diagram"));
                firstChoices.putIfAbsent(page.number(), choice);
                if (!choice.status().equals("matched")) {
                    continue;
                }
                Choice reverse = choose(choice.sheet(), remainingPromis, weights, "PROMIS",
                        !choice.sheet().kind().equals("diagram"));
                if (reverse.status().equals("matched") && reverse.sheet().number() == page.number()) {
                    newlyMatched.add(new Entry(diagram(page), diagram(choice.sheet()), "matched", choice.reason()));
                }
            }
            for (Entry entry : newlyMatched) {
                confirmed.put(entry.promis().page(), entry);
                matchedEplan.add(entry.eplan().page());
            }
        } while (!newlyMatched.isEmpty());

        Set<Integer> mentionedEplan = new HashSet<>();
        List<Entry> pairs = new ArrayList<>();
        for (Sheet page : promis) {
            if (page.kind().equals("non_diagram")) {
                continue;
            }
            Entry match = confirmed.get(page.number());
            if (match != null) {
                pairs.add(match);
                continue;
            }
            boolean uncertainSource = !page.kind().equals("diagram");
            if (uncertainSource && page.description().startsWith("Table-like grid")) {
                pairs.add(new Entry(diagram(page), null, "uncertain", page.description()));
                continue;
            }
            Choice choice = choose(page, remainingEplan, weights, "EPLAN", uncertainSource);
            if (!choice.status().equals("matched")) {
                if (choice.sheet() != null) {
                    mentionedEplan.add(choice.sheet().number());
                }
                Choice first = firstChoices.get(page.number());
                if (choice.status().equals("unmatched") && first != null && first.sheet() != null
                        && matchedEplan.contains(first.sheet().number())) {
                    pairs.add(new Entry(diagram(page), null, "uncertain",
                            "The closest candidate is already matched to another PROMIS page; manual review required."));
                    continue;
                }
                if (uncertainSource && choice.status().equals("unmatched")) {
                    pairs.add(new Entry(diagram(page), null, "uncertain",
                            page.description() + " No confident EPLAN match was found from tags/signals."));
                    continue;
                }
                pairs.add(new Entry(diagram(page), choice.sheet() == null ? null : diagram(choice.sheet()),
                        choice.status(), choice.reason()));
                continue;
            }
            Choice reverse = choose(choice.sheet(), remainingPromis, weights, "PROMIS",
                    !choice.sheet().kind().equals("diagram"));
            if (!reverse.status().equals("matched") || reverse.sheet().number() != page.number()) {
                mentionedEplan.add(choice.sheet().number());
                pairs.add(new Entry(diagram(page), diagram(choice.sheet()), "uncertain",
                        "The closest EPLAN sheet is PDF page " + choice.sheet().number()
                                + ", but the overlap is not mutual. " + choice.reason()));
                continue;
            }
            throw new IllegalStateException("Mutual match was not reserved during matching.");
        }
        for (Sheet page : eplan) {
            if (page.kind().equals("uncertain")
                    && !matchedEplan.contains(page.number())
                    && !mentionedEplan.contains(page.number())) {
                pairs.add(new Entry(null, diagram(page), "uncertain", page.description()));
            }
        }
        for (Sheet page : eplanDiagrams) {
            if (!matchedEplan.contains(page.number()) && !mentionedEplan.contains(page.number())) {
                pairs.add(new Entry(null, diagram(page), "unmatched",
                        "No PROMIS schematic shared a distinctive device tag or sheet description."));
            }
        }
        return new Mapping(promis.stream().filter(page -> !page.kind().equals("non_diagram"))
                        .map(PdfComparison::diagram).toList(),
                eplan.stream().filter(page -> !page.kind().equals("non_diagram"))
                        .map(PdfComparison::diagram).toList(), pairs);
    }

    private record Choice(String status, Sheet sheet, String reason) {}
    private record Rank(Sheet sheet, double score, double sharedWeight, List<String> tags, List<String> titles) {}
    private record Weights(Map<String, Double> idf, Map<String, Integer> documents) {}

    // Scores all eligible candidate sheets against a source sheet and selects a matched, uncertain, or unmatched result.
    private static Choice choose(Sheet page, List<Sheet> candidates, Weights weights, String otherLabel,
                                 boolean uncertainSource) {
        Rank best = null;
        Rank second = null;
        for (Sheet candidate : candidates) {
            if (candidate.number() == page.number() && candidate.image().equals(page.image())) {
                continue;
            }
            List<String> shared = sharedTags(page.tags(), candidate.tags());
            List<String> signals = sharedTags(page.signals(), candidate.signals());
            List<String> titles = page.tags().size() == 1
                    ? sharedTags(page.titleTokens(), candidate.titleTokens()) : List.of();
            if (!usableCandidate(shared, signals, titles, page, candidate, weights)) {
                continue;
            }
            double score = 0;
            double sharedWeight = 0;
            for (String tag : shared) {
                double weight = weights.idf().getOrDefault(tag, 1.0);
                score += weight;
                sharedWeight += weight;
            }
            for (String signal : signals) {
                double weight = weights.idf().getOrDefault(signal, 1.0);
                score += weight;
                sharedWeight += weight;
            }
            score += jaccard(page.tags(), candidate.tags(), shared.size()) * 1.3;
            score += jaccard(page.signals(), candidate.signals(), signals.size()) * 0.4;
            double extraPenalty = page.tags().size() == 1 ? 0.5 : 0.15;
            score -= (candidate.tags().size() - shared.size()) * extraPenalty;
            score -= (candidate.signals().size() - signals.size()) * 0.05;
            if (page.tags().size() == 1) {
                score += Math.min(0.4, titles.size() * 0.1);
                if (machinesAgree(page, candidate)) {
                    score += 0.05;
                }
            }
            Rank rank = new Rank(candidate, score, sharedWeight, shared, signals);
            if (best == null || score > best.score()) {
                second = best;
                best = rank;
            } else if (second == null || score > second.score()) {
                second = rank;
            }
        }
        if (best == null) {
            return new Choice("unmatched", null,
                    "No " + otherLabel + " schematic shared a distinctive device tag or sheet description.");
        }
        double margin = second == null ? Double.POSITIVE_INFINITY : best.score() - second.score();
        double requiredMargin = uncertainSource ? UNCERTAIN_SOURCE_SCORE_MARGIN : BASE_SCORE_MARGIN;
        if (second != null && margin < requiredMargin) {
            String evidence = evidence(best);
            return new Choice("uncertain", best.sheet(), "PDF page " + best.sheet().number()
                    + " and PDF page " + second.sheet().number()
                    + " are too close to separate confidently (" + evidence
                    + "), so this sheet was not matched automatically.");
        }
        if (uncertainSource && best.sharedWeight() < UNCERTAIN_SOURCE_MIN_SHARED_WEIGHT) {
            return new Choice("uncertain", best.sheet(), "PDF page " + best.sheet().number()
                    + " was the closest by tags/signals, but evidence is too weak to auto-match.");
        }
        String evidence = evidence(best);
        return new Choice("matched", best.sheet(), "Closest " + otherLabel + " PDF page "
                + best.sheet().number() + " — " + evidence + ".");
    }

    // Checks whether a candidate shares enough tags, signals, or distinctive single-tag clues to be scored.
    private static boolean usableCandidate(List<String> shared, List<String> signals, List<String> titles,
                                           Sheet page, Sheet candidate, Weights weights) {
        if (shared.size() >= 2 || !signals.isEmpty()) {
            return true;
        }
        if (shared.size() == 1) {
            boolean distinctive = weights.documents().getOrDefault(shared.get(0), 0) <= 2;
            return distinctive || (page.tags().size() == 1 && !titles.isEmpty());
        }
        return false;
    }

    // Checks whether two sheets refer to the same or overlapping machine identifier.
    private static boolean machinesAgree(Sheet left, Sheet right) {
        if (left.machine().isEmpty() || right.machine().isEmpty()) {
            return false;
        }
        return left.machine().equals(right.machine())
                || left.machine().contains(right.machine())
                || right.machine().contains(left.machine());
    }

    // Computes Jaccard overlap from the shared count and source sets.
    private static double jaccard(Set<String> left, Set<String> right, int sharedCount) {
        int union = left.size() + right.size() - sharedCount;
        return union <= 0 ? 0 : (double) sharedCount / union;
    }

    // Formats a human-readable summary of the shared tags and signals supporting a candidate rank.
    private static String evidence(Rank rank) {
        StringBuilder text = new StringBuilder();
        if (!rank.tags().isEmpty()) {
            text.append("shared device tags ").append(summarize(rank.tags(), 12));
        }
        if (!rank.titles().isEmpty()) {
            if (text.length() > 0) {
                text.append("; ");
            }
            text.append("sheet signals ").append(summarize(rank.titles(), 8));
        }
        return text.length() == 0 ? "one shared device tag" : text.toString();
    }

    // Returns the sorted intersection of two tag or token sets.
    private static List<String> sharedTags(Set<String> left, Set<String> right) {
        List<String> shared = new ArrayList<>();
        for (String tag : left) {
            if (right.contains(tag)) {
                shared.add(tag);
            }
        }
        shared.sort(Comparator.naturalOrder());
        return shared;
    }

    // Computes document frequencies and IDF weights for device tags and signals across all diagram sheets.
    private static Weights weights(List<Sheet> left, List<Sheet> right) {
        Map<String, Integer> documents = new HashMap<>();
        int total = left.size() + right.size();
        for (List<Sheet> side : List.of(left, right)) {
            for (Sheet sheet : side) {
                for (String tag : sheet.tags()) {
                    documents.merge(tag, 1, Integer::sum);
                }
                for (String signal : sheet.signals()) {
                    documents.merge(signal, 1, Integer::sum);
                }
            }
        }
        Map<String, Double> idf = new HashMap<>();
        documents.forEach((tag, count) -> idf.put(tag, Math.log((total + 1.0) / (count + 1.0)) + 1.0));
        return new Weights(idf, documents);
    }

    // Filters a list of sheets down to only those classified as diagrams.
    private static List<Sheet> diagrams(List<Sheet> sheets) {
        return sheets.stream().filter(sheet -> sheet.kind().equals("diagram")).toList();
    }

    // Filters a list of sheets down to schematic candidates (diagram or sparse uncertain, excluding table-like uncertain).
    private static List<Sheet> schematics(List<Sheet> sheets) {
        return sheets.stream()
                .filter(sheet -> sheet.kind().equals("diagram")
                        || (sheet.kind().equals("uncertain")
                                && !sheet.description().startsWith("Table-like grid")))
                .toList();
    }

    // Classifies every page in a PDF and extracts its device tags, signals, title tokens, and machine key.
    static List<Sheet> readSheets(Path pdf, String label) throws IOException {
        List<Sheet> sheets = new ArrayList<>();
        try (PDDocument document = open(pdf, label)) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            List<PageClassifier.Result> classifications = PageClassifier.classify(document);
            List<String> rawTexts = new ArrayList<>();
            List<String> normalizedTexts = new ArrayList<>();
            List<String> pageTitles = new ArrayList<>();
            List<Set<String>> pageTags = new ArrayList<>();
            List<Set<String>> pageSignals = new ArrayList<>();
            List<Boolean> hasSchematicIdentifiers = new ArrayList<>();
            for (int i = 0; i < document.getNumberOfPages(); i++) {
                int number = i + 1;
                stripper.setStartPage(number);
                stripper.setEndPage(number);
                String raw = stripper.getText(document);
                String normalized = normalize(raw);
                String title = sheetTitle(normalized);
                Set<String> tags = deviceTags(raw);
                Set<String> signals = new LinkedHashSet<>(signalTags(title));
                signals.addAll(channelTags(raw));
                rawTexts.add(raw);
                normalizedTexts.add(normalized);
                pageTitles.add(title);
                pageTags.add(tags);
                pageSignals.add(signals);
                hasSchematicIdentifiers.add(!tags.isEmpty() || !signals.isEmpty());
            }
            classifications = PageClassifier.refineTitles(classifications, pageTitles, hasSchematicIdentifiers);
            for (int i = 0; i < document.getNumberOfPages(); i++) {
                int number = i + 1;
                String normalized = normalizedTexts.get(i);
                Set<String> tags = pageTags.get(i);
                String title = pageTitles.get(i);
                Set<String> signals = pageSignals.get(i);
                Set<String> titles = titleTokens(title);
                String machine = machineKey(normalized);
                PageClassifier.Result classification = classifications.get(i);
                Path image = pdf.getParent().resolve("rendered-pages")
                        .resolve(label.toLowerCase(Locale.ROOT) + "-page-" + number + ".png");
                sheets.add(new Sheet(number, image, classification.kind(), classification.description(), Set.copyOf(tags), Set.copyOf(signals),
                        Set.copyOf(titles), machine));
            }
        }
        return sheets;
    }

    // Lowercases and normalizes whitespace, spaced-out letters, hyphens, and I/O signal notation in raw PDF text.
    static String normalize(String text) {
        String flat = text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        flat = Pattern.compile("\\b(?:[a-z]\\s+){3,}[a-z]\\b").matcher(flat)
                .replaceAll(match -> match.group().replace(" ", ""));
        flat = flat.replaceAll("\\s*-\\s*", "-");
        return Pattern.compile("\\b([a-z])\\s+([a-z])\\s*\\.\\s*(\\d)\\s+(\\d)\\b").matcher(flat)
                .replaceAll(match -> match.group(1) + match.group(2) + "." + match.group(3) + match.group(4));
    }

    // Extracts distinct schematic device tags from page text while excluding non-device unit/terminal letters.
    static Set<String> deviceTags(String text) {
        Set<String> tags = new LinkedHashSet<>();
        Matcher matcher = DEVICE_TAG.matcher(text.toUpperCase(Locale.ROOT));
        while (matcher.find()) {
            String tag = matcher.group(1);
            String letters = tag.replaceAll("\\d", "");
            if (!NON_DEVICE_LETTERS.contains(letters)) {
                tags.add(tag);
            }
        }
        return tags;
    }

    // Extracts the sheet title from normalized page text using known PROMIS/EPLAN title-block patterns.
    static String sheetTitle(String normalized) {
        Matcher drawn = DRAWN_TITLE.matcher(normalized);
        if (drawn.find()) {
            String candidate = cleanTitle(drawn.group(1));
            if (candidate.length() > 1) {
                return candidate;
            }
            Matcher preDrawn = PRE_DRAWN_TITLE.matcher(normalized);
            if (preDrawn.find()) {
                return cleanTitle(preDrawn.group(1));
            }
            return candidate;
        }
        Matcher preDrawn = PRE_DRAWN_TITLE.matcher(normalized);
        if (preDrawn.find()) {
            return cleanTitle(preDrawn.group(1));
        }
        Matcher released = RELEASED_TITLE.matcher(normalized);
        return released.find() ? cleanTitle(released.group(1)) : "";
    }

    // Removes trailing single-letter artifacts and collapses extra whitespace in an extracted title.
    private static String cleanTitle(String title) {
        return title.replaceAll("\\s+[a-z]$", "").replaceAll("\\s+", " ").trim();
    }

    // Extracts signal addresses and same-prefix ranges from a sheet title.
    static Set<String> signalTags(String title) {
        Set<String> signals = new LinkedHashSet<>();
        Matcher range = SIGNAL_RANGE.matcher(title);
        while (range.find()) {
            String first = range.group(2);
            String last = range.group(3);
            if (first.length() == last.length() && first.length() <= 6) {
                int start = Integer.parseInt(first);
                int end = Integer.parseInt(last);
                String prefix = range.group(1).toUpperCase(Locale.ROOT);
                if (end >= start && end - start <= 32) {
                    for (int number = start; number <= end; number++) {
                        signals.add(prefix + "." + String.format(Locale.ROOT, "%0" + first.length() + "d", number));
                    }
                }
            }
        }
        Matcher matcher = SIGNAL.matcher(title);
        while (matcher.find()) {
            signals.add(matcher.group(1).toUpperCase(Locale.ROOT));
        }
        return signals;
    }

    static Set<String> channelTags(String text) {
        Set<String> signals = new LinkedHashSet<>();
        Matcher matcher = CHANNEL.matcher(text);
        while (matcher.find()) {
            signals.add((matcher.group(1) + "." + matcher.group(2))
                    .replaceAll("[ \\t]", "").toUpperCase(Locale.ROOT));
        }
        return signals;
    }

    // Splits a sheet title into meaningful non-boilerplate word tokens for single-tag matching.
    static Set<String> titleTokens(String title) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String word : title.split("[^a-z0-9]+")) {
            if (word.length() >= 4 && !TITLE_BOILERPLATE.contains(word) && !word.matches("\\d+")) {
                tokens.add(word);
            }
        }
        return tokens;
    }

    // Extracts the base machine identifier (stripping any trailing dash suffix) from normalized text.
    static String machineKey(String normalized) {
        Matcher matcher = MACHINE_KEY.matcher(normalized);
        if (!matcher.find()) {
            return "";
        }
        String value = matcher.group(1);
        int dash = value.indexOf('-');
        return dash > 0 ? value.substring(0, dash) : value;
    }

    // Formats up to `limit` items as a comma-separated list and appends a count of any remaining items.
    private static String summarize(Iterable<String> tags, int limit) {
        StringBuilder text = new StringBuilder();
        int count = 0;
        int extra = 0;
        for (String tag : tags) {
            count++;
            if (count <= limit) {
                if (text.length() > 0) {
                    text.append(", ");
                }
                text.append(tag);
            } else {
                extra++;
            }
        }
        if (extra > 0) {
            text.append(", and ").append(extra).append(" more");
        }
        return text.toString();
    }

    // Renders all mapped non-excluded PDF pages to PNG files while reporting progress.
    private static void renderPages(Path pdf, String label, List<Diagram> pages, Listener listener) throws Exception {
        if (pages.isEmpty()) {
            return;
        }
        try (PDDocument document = open(pdf, label)) {
            PDFRenderer renderer = new PDFRenderer(document);
            Path imageDir = pdf.getParent().resolve("rendered-pages");
            Files.createDirectories(imageDir);
            int done = 0;
            for (Diagram page : pages) {
                int number = page.page();
                done++;
                if (done == 1 || done == pages.size() || done % 5 == 0) {
                    listener.progress("Rendering " + label + " page images (" + done + " of " + pages.size() + ").");
                }
                renderPage(document, renderer, number, imageDir.resolve(
                        label.toLowerCase(Locale.ROOT) + "-page-" + number + ".png"));
            }
        }
    }

    // Renders a single 1-based PDF page to a cropped PNG image capped at 150 DPI and 4096 pixels.
    private static void renderPage(PDDocument document, PDFRenderer renderer, int number, Path imagePath) throws IOException {
        PDRectangle box = document.getPage(number - 1).getCropBox();
        float longest = Math.max(box.getWidth(), box.getHeight());
        if (!Float.isFinite(longest) || longest <= 0) {
            throw new IOException("PDF page " + number + " has invalid dimensions.");
        }
        float dpi = Math.min(150f, 4096f * 72f / longest);
        BufferedImage image = renderer.renderImageWithDPI(number - 1, dpi, ImageType.RGB);
        try {
            if (!ImageIO.write(trimWhiteMargins(image), "PNG", imagePath.toFile())) {
                throw new IOException("No PNG writer is available.");
            }
        } finally {
            image.flush();
        }
    }

    // Converts an internal Sheet record into a serializable Diagram summary for the mapping output.
    private static Diagram diagram(Sheet sheet) {
        return new Diagram(sheet.number(), sheet.image().getFileName().toString(), sheet.kind(), sheet.description());
    }

    // Resolves and validates the rendered PNG path for a mapped diagram page.
    private static Path imagePath(Path pdf, Diagram diagram) throws IOException {
        Path directory = pdf.getParent().resolve("rendered-pages").toAbsolutePath().normalize();
        Path image = directory.resolve(diagram.image()).normalize();
        if (!image.getParent().equals(directory) || !Files.isRegularFile(image)) {
            throw new IOException("A mapped page image is unavailable.");
        }
        return image;
    }

    // Crops outer pure-white margins from a rendered page image, preserving a 12-pixel padding.
    static BufferedImage trimWhiteMargins(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        int left = width, top = height, right = -1, bottom = -1;
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            image.getRGB(0, y, width, 1, row, 0, width);
            for (int x = 0; x < width; x++) {
                if ((row[x] & 0x00ffffff) != 0x00ffffff) {
                    left = Math.min(left, x);
                    right = Math.max(right, x);
                    top = Math.min(top, y);
                    bottom = y;
                }
            }
        }
        if (right < 0) {
            return image;
        }
        left = Math.max(0, left - 12);
        top = Math.max(0, top - 12);
        right = Math.min(width - 1, right + 12);
        bottom = Math.min(height - 1, bottom + 12);
        return image.getSubimage(left, top, right - left + 1, bottom - top + 1);
    }

    // Opens a PDF document and verifies that it is readable, unencrypted, and has at least one page.
    static PDDocument open(Path pdf, String label) throws IOException {
        PDDocument document;
        try {
            document = Loader.loadPDF(pdf.toFile());
        } catch (IOException ex) {
            throw new IllegalArgumentException("The " + label + " PDF is invalid, unreadable, or password-protected.", ex);
        }
        if (document.isEncrypted() || document.getNumberOfPages() == 0) {
            document.close();
            throw new IllegalArgumentException("The " + label + " PDF must be unencrypted and contain at least one page.");
        }
        return document;
    }
}
