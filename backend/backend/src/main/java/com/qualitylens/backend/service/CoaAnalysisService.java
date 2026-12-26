package com.qualitylens.backend.service;

import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic rules over table cells. PASS needs a positive comparison,
 * FAIL needs a definite violation, everything else is REVIEW.
 */
@Service
public class CoaAnalysisService {

    /** Parameters every certificate must contain, e.g. List.of("Assay", "pH"). Empty = none. */
    private static final List<String> REQUIRED = List.of();

    private static final String NUM = "\\d+(?:\\.\\d+)?";
    private static final String UNIT = "(?:%(?:\\s*(?:w/w|w/v|v/v))?|ppm|ppb|g/ml|gm/ml|g/cm3|mg/kg|mg/g|cfu/g|cfu/ml|°\\s*C)";

    private static final Pattern RANGE = Pattern.compile(
            "(?i)(?<![\\w.])(" + NUM + ")\\s*(" + UNIT + ")?\\s*(?:-|\\bto\\b)\\s*(" + NUM + ")\\s*(" + UNIT + ")?");
    private static final Pattern LIMIT = Pattern.compile(
            "(?i)(?<![A-Za-z])(NMT|NLT|Not more than|Not less than|not greater than|More than|Greater than|Less than|Maximum|Minimum|Max\\.?|Min\\.?|<=|>=|<|>)"
                    + "\\s*[:=]?\\s*(" + NUM + ")\\s*(" + UNIT + ")?");
    private static final Pattern VALUE = Pattern.compile(
            "(?i)^([<>])?\\s*(" + NUM + ")\\s*(" + UNIT + ")?\\.?$");
    private static final Pattern BETWEEN = Pattern.compile(
            "(?i)\\bbetween\\s*(" + NUM + ")\\s*(" + UNIT + ")?\\s*and\\s*(" + NUM + ")\\s*(" + UNIT + ")?");
    private static final Pattern PLUS_MINUS = Pattern.compile(
            "(?i)(" + NUM + ")\\s*(" + UNIT + ")?\\s*±\\s*(" + NUM + ")\\s*(" + UNIT + ")?");
    private static final Pattern RANGE_RESULT = Pattern.compile("(?i)^" + RANGE.pattern().substring(4) + "$");
    /** Specification and result that ended up in one cell, e.g. "NMT 0.05% 0.072% - FAIL". */
    private static final Pattern MERGED = Pattern.compile("(?i)^((?:" + LIMIT.pattern().substring(4)
            + "|" + RANGE.pattern().substring(4) + "))\\s+((?:" + NUM + ")\\s*(?:" + UNIT + ")?)$");
    private static final Pattern VERDICT_SUFFIX = Pattern.compile(
            "(?i)(?<=[\\dC%m])\\s*[-|:]?\\s*\\b(pass|passed|fail|failed|complies|conforms|does not comply)\\s*$");
    private static final Pattern SOLUBILITY = Pattern.compile(
            "(?i)(?:(?:very|freely|sparingly|slightly|practically)\\s+)*(?:in)?soluble\\s+in\\s+.+?"
                    + "(?=\\s*(?:[,;.]|\\band\\b)?\\s*(?:(?:very|freely|sparingly|slightly|practically)\\s+)*(?:in)?soluble\\s+in\\b|\\s*[;.]?$)");
    private static final Pattern VERDICT = Pattern.compile(
            "(?i)\\b(?:does not comply|not complies|complies|conforms|passes|passed|pass|failed|fails|fail)\\b");
    private static final Pattern MARKED_FAIL = Pattern.compile("(?i)[-–—|:]\\s*fail(ed)?\\s*$");
    private static final Pattern BATCH = Pattern.compile(
            "(?i)\\b(?:batch|lot)\\s*(?:no\\b\\.?|number)\\s*[:\\-]?\\s*([A-Z0-9/\\-]*\\d[A-Z0-9/\\-]*)");
    private static final Pattern BATCH_SIZE = Pattern.compile(
            "(?i)\\bbatch\\s*size\\s*[:\\-]?\\s*(\\d[\\d,.]*\\s*(?:kgs?|g|mg|l|ml|mt|nos)\\b)");
    private static final Pattern GRADE = Pattern.compile("\\bGrade\\s*:\\s*([A-Za-z0-9.]+)");
    private static final Pattern DECLARED = Pattern.compile(
            "(?i)\\b(?:test|overall)\\s*result\\s*:\\s*(not passed|passed|pass|failed|fail|rejected)\\b");

    private static final Map<Pattern, String> ALIASES = new LinkedHashMap<>();

    private static void alias(String regex, String name) {
        ALIASES.put(Pattern.compile(regex), name);
    }

    static {
        alias("(?i)\\b(description|appearance)\\b", "Appearance");
        alias("(?i)\\b(loss on drying|moisture|water content)\\b|\\bLOD\\b|^Water\\b", "Moisture");
        alias("(?i)^chlorides?\\b", "Chloride");
        alias("(?i)\\bsulph?ated ash\\b", "Sulphated Ash");
        alias("(?i)\\bresidue on ignition\\b", "Residue on Ignition");
        alias("(?i)\\bassay\\b", "Assay");
        alias("\\bpH\\b", "pH");
        alias("(?i)\\bheavy metals?\\b", "Heavy Metals");
        alias("(?i)\\bnitrogen\\b", "Nitrogen");
        alias("(?i)\\biodide\\b", "Iodide");
        alias("(?i)\\bbulk density\\b", "Bulk Density");
    }

    public Map<String, Object> analyze(PdfTextExtractionService.ExtractionResult extraction) {
        List<Map<String, Object>> certificates = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        List<PdfTextExtractionService.Page> pages = extraction.getPages();
        Map<String, Object> certificate = null;

        for (PdfTextExtractionService.Page page : pages) {
            String batch = first(BATCH, page.getText());
            // A page starts a new certificate when it carries a different batch number or grade.
            String grade = first(GRADE, page.getText());
            boolean continuation = certificate != null
                    && (batch == null || batch.equals(certificate.get("batchNumber")))
                    && (grade == null || grade.equals(certificate.get("grade")))
                    && !page.isScanned();
            if (!continuation) {
                certificate = new LinkedHashMap<>();
                certificate.put("page", page.getNumber());
                certificate.put("grade", grade);
                certificate.put("batchNumber", batch);
                certificate.put("batchSize", first(BATCH_SIZE, page.getText()));
                certificate.put("declaredResult", null);
                certificates.add(certificate);
            }
            String declared = first(DECLARED, page.getText());
            if (declared != null) certificate.put("declaredResult", declared.toUpperCase());

            for (PdfTextExtractionService.Row row : page.getRows()) {
                for (Map<String, Object> result : solubility(row)) {
                    if (page.isScanned()) verifyOcr(result, row);
                    tag(result, certificate, page.getNumber());
                    rows.add(result);
                }
            }
            // Never let a page disappear silently.
            // A signature or notes page is fine; a page that mentions limits but gave no rows is not.
            boolean expectsTable = page.isScanned() || pages.size() == 1
                    || page.getText().matches("(?is).*\\b(NMT|NLT|specification|not more than|not less than)\\b.*");
            if (page.getRows().isEmpty() && expectsTable) {
                Map<String, Object> missing = item("Page " + page.getNumber(), "Not identified", "Not identified",
                        "REVIEW", page.isScanned()
                                ? "Scanned page: no results table could be read. Check it by eye."
                                : "No results table was recognised on this page.");
                tag(missing, certificate, page.getNumber());
                rows.add(missing);
            }
        }

        for (Map<String, Object> c : certificates) {
            for (String required : REQUIRED) {
                if (rows.stream().noneMatch(r -> r.get("certificate").equals(label(c))
                        && required.equals(r.get("canonicalParameter")))) {
                    Map<String, Object> missing = item(required, "Not present in document", "Not present in document",
                            "REVIEW", "Required parameter not found on this certificate.");
                    tag(missing, c, (Integer) c.get("page"));
                    rows.add(missing);
                }
            }
            List<Map<String, Object>> own = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (r.get("certificate").equals(label(c))) own.add(r);
            }
            String status = overall(own);
            c.put("certificate", label(c));
            c.put("ruleStatus", status);
            String declared = (String) c.get("declaredResult");
            // The declared verdict is shown next to ours. It never overrides the rules.
            c.put("conflict", declared != null && status.equals("FAIL") && declared.startsWith("PASS"));
        }

        if (certificates.size() > 1) {
            for (Map<String, Object> r : rows) {
                Object grade = r.get("grade") != null ? r.get("grade") : "p" + r.get("page");
                r.put("parameter", r.get("parameter") + " (" + grade + ")");
            }
        }

        Map<String, Object> analysis = new LinkedHashMap<>();
        analysis.put("overallStatus", overall(rows));
        analysis.put("totalParameters", rows.size());
        analysis.put("passCount", (int) count(rows, "PASS"));
        analysis.put("failCount", (int) count(rows, "FAIL"));
        analysis.put("reviewCount", (int) count(rows, "REVIEW"));
        analysis.put("certificates", certificates);
        analysis.put("parameters", rows);
        return analysis;
    }

    private static final class Spec {
        Double min, max;
        boolean strictMin, strictMax;
        String unit = "";
    }

    /** One row per solvent when a solubility cell lists several. */
    private List<Map<String, Object>> solubility(PdfTextExtractionService.Row row) {
        List<String> specs = phrases(norm(row.getSpecification()));
        // Split only if nothing else is left in the cell, so no text can vanish.
        String leftover = SOLUBILITY.matcher(norm(row.getSpecification())).replaceAll("").replaceAll("(?i)\\band\\b|[\\s,;.]", "");
        if (specs.size() < 2 || !leftover.isEmpty()) return List.of(evaluate(row));

        String all = norm(row.getResult());
        boolean verdict = all.matches("(?i)(complies|conforms|passes|passed|pass)\\.?");
        List<String> results = phrases(all);
        // One verdict per line, e.g. "Complies Complies Complies", follows the order of the specifications.
        List<String> verdicts = new ArrayList<>();
        Matcher each = VERDICT.matcher(all);
        while (each.find()) verdicts.add(each.group());
        boolean stacked = verdicts.size() == specs.size() && VERDICT.matcher(all).replaceAll("").matches("[\\s.,;]*");
        List<Map<String, Object>> out = new ArrayList<>();
        for (String spec : specs) {
            String solvent = solvent(spec);
            String result = stacked ? verdicts.get(out.size()) : verdict ? all : results.stream().filter(r -> solvent(r).equals(solvent))
                    .findFirst().orElse("");
            String name = "Solubility - " + spec.replaceFirst("(?i)^.*?soluble\\s+in\\s+", "");
            out.add(evaluate(new PdfTextExtractionService.Row("", name, spec, result)));
        }
        return out;
    }

    private static List<String> phrases(String text) {
        List<String> found = new ArrayList<>();
        Matcher m = SOLUBILITY.matcher(text);
        while (m.find()) found.add(m.group().trim());
        return found;
    }

    private static String solvent(String phrase) {
        return clean(phrase.replaceFirst("(?i)^.*?soluble\\s+in\\s+", ""));
    }

    /** OCR can misread digits, so doubtful rows are never decided automatically. */
    private static void verifyOcr(Map<String, Object> result, PdfTextExtractionService.Row row) {
        boolean lostDecimal = (row.getSpecification() + " " + row.getResult()).matches(".*(?<![\\d.,/-])0\\d.*");
        if (row.getConfidence() < 70 || lostDecimal) {
            result.put("status", "REVIEW");
            result.put("explanation", "Low-confidence OCR reading; check this row against the scan.");
        } else {
            result.put("explanation", result.get("explanation") + " Read by OCR; confirm against the scan.");
        }
    }

    /** A FAIL printed by the laboratory is never turned into PASS. */
    private Map<String, Object> evaluate(PdfTextExtractionService.Row row) {
        Map<String, Object> out = compare(row);
        if (!MARKED_FAIL.matcher(norm(row.getResult())).find()) return out;
        if (out.get("status").equals("PASS")) {
            out.put("status", "REVIEW");
            out.put("explanation", "The certificate marks this FAIL but the values appear to comply. Check it.");
        } else if (out.get("status").equals("REVIEW")) {
            out.put("status", "FAIL");
            out.put("explanation", "The certificate itself marks this result as FAIL.");
        }
        return out;
    }

    private Map<String, Object> compare(PdfTextExtractionService.Row row) {
        String label = row.getName();
        String section = row.getSection().replaceFirst("^[A-Z]\\.\\s*", "").replaceFirst("\\s*\\(.*\\)$", "");
        if (!section.isEmpty() && (label.matches("(?i)^(Test|Result)\\b.*") || (label.length() <= 2 && !label.equalsIgnoreCase("pH")))) {
            label = section + " - " + label;
        }

        String spec = norm(row.getSpecification());
        String result = norm(row.getResult());
        if (result.isEmpty()) {
            Matcher merged = MERGED.matcher(VERDICT_SUFFIX.matcher(spec).replaceFirst(""));
            if (merged.matches()) {
                spec = merged.group(1).trim();
                result = merged.group(merged.groupCount()).trim();
            }
        }
        String name = canonical(label);
        String shownSpec = spec.isEmpty() ? "Not identified" : spec;
        String shownResult = result.isEmpty() ? "Not identified" : result;

        if (spec.isEmpty() || result.isEmpty()) {
            return item(label, shownSpec, shownResult, "REVIEW", "The specification or result cell is empty.");
        }

        // The certificate's own verdict must not hide the measured value.
        String measured = VERDICT_SUFFIX.matcher(result).replaceFirst("")
                .replaceAll("(?i)\\s*\\(?\\bon\\s+(the\\s+)?(dried|anhydrous|as[ -]is)\\s+(basis|substance)\\b\\)?", "").trim();

        // Pass/fail wording
        String words = result.toLowerCase().replaceAll("[^a-z ]", " ").trim();
        if (!measured.matches(".*\\d.*")) {
            if (words.matches(".*\\b(not|non|fail|fails|failed)\\b.*(compl|conform|pass|concordant).*") || words.matches("fails?|failed")) {
                return item(label, shownSpec, shownResult, "FAIL", "The certificate reports this test as not met.");
            }
            if (words.matches("((complies|conforms|passes|passed|pass)\\s*)+")) {
                return item(label, shownSpec, shownResult, "PASS", "Verdict as declared on the certificate.");
            }
        }

        if (measured.matches("(?i)(not detected|n\\.?d\\.?|bdl|below detection limit)")) {
            Spec limits = limits(spec);
            boolean ok = limits != null && limits.max != null && limits.min == null;
            return item(label, shownSpec, shownResult, ok ? "PASS" : "REVIEW",
                    ok ? "Not detected against an upper limit." : "Cannot compare 'Not Detected' with this limit.");
        }

        Matcher value = VALUE.matcher(measured);
        Matcher range = RANGE_RESULT.matcher(measured);
        String sign = null, unit;
        double low, high;
        if (value.matches()) {
            sign = value.group(1);
            low = high = Double.parseDouble(value.group(2));
            unit = unit(value.group(3));
        } else if (range.matches()) { // e.g. a melting range: both ends must comply
            low = Double.parseDouble(range.group(1));
            high = Double.parseDouble(range.group(3));
            unit = unit(range.group(4) != null ? range.group(4) : range.group(2));
        } else {
            boolean same = variants(spec).contains(clean(result));
            return item(label, shownSpec, shownResult, same ? "PASS" : "REVIEW",
                    same ? "Description matches the specification." : "Wording differs; compare by eye.");
        }

        Spec s = limits(spec);
        if (s == null) {
            return item(label, shownSpec, shownResult, "REVIEW", "No numeric limit could be read.");
        }
        if (!base(s.unit).equals(base(unit))) {
            return item(label, shownSpec, shownResult, "REVIEW",
                    "Unit missing or different (specification '" + s.unit + "', result '" + unit + "').");
        }
        if (s.min != null && s.max != null && s.min > s.max) {
            return item(label, shownSpec, shownResult, "REVIEW", "Lower limit is above upper limit.");
        }
        for (Double n : new Double[]{low, high, s.min, s.max}) {
            if (n == null) continue;
            if (name.equals("pH") && n > 14) {
                return item(label, shownSpec, shownResult, "REVIEW", "pH must be between 0 and 14.");
            }
            // Recovery-type values may exceed 100%.
            if (base(unit).equals("%") && n > (name.equals("Assay") ? 120 : 100)) {
                return item(label, shownSpec, shownResult, "REVIEW", "Impossible percentage.");
            }
        }

        if (sign != null) {
            // "<x" means the true value is below x, so it meets an upper limit of x or more.
            boolean ok = sign.equals("<") && s.max != null && s.min == null && low <= s.max;
            return item(label, shownSpec, shownResult, ok ? "PASS" : "REVIEW",
                    ok ? "Reported bound is within the upper limit." : "A bound result cannot settle this limit.");
        }

        boolean ok = (s.min == null || (s.strictMin ? low > s.min : low >= s.min))
                && (s.max == null || (s.strictMax ? high < s.max : high <= s.max));
        return item(label, shownSpec, shownResult, ok ? "PASS" : "FAIL",
                label + " " + shownResult + (ok ? " meets " : " is outside ") + shownSpec + ".");
    }

    private Spec limits(String text) {
        // "must not be greater than" is an upper limit, not "greater than".
        text = text.replaceAll("(?i)\\bnot\\s+be\\s+(more|greater|less)\\s+than\\b", "not $1 than")
                .replaceAll("(?i)\\b(?:(?:must|should|shall|does)\\s+)?not\\s+(?:to\\s+)?exceed(?:s|ing)?\\b", "NMT");
        Spec s = new Spec();
        // Handles one limit, or two: "NLT 9.0 % and NMT 12.0 %".
        Matcher limit = LIMIT.matcher(text);
        while (limit.find()) {
            String op = limit.group(1).toLowerCase();
            double n = Double.parseDouble(limit.group(2));
            if (op.equals("nlt") || op.startsWith("not less") || op.startsWith("min") || op.startsWith(">")
                    || op.startsWith("more") || op.startsWith("greater")) {
                s.min = n;
                s.strictMin = op.equals(">") || op.startsWith("more") || op.startsWith("greater");
            } else {
                s.max = n;
                s.strictMax = op.equals("<") || op.startsWith("less");
            }
            if (limit.group(3) != null) s.unit = unit(limit.group(3));
        }
        if (s.min != null || s.max != null) return s;

        Matcher range = BETWEEN.matcher(text);
        if (!range.find()) range = RANGE.matcher(text);
        if (range.reset().find()) {
            s.min = Double.parseDouble(range.group(1));
            s.max = Double.parseDouble(range.group(3));
            s.unit = unit(range.group(4) != null ? range.group(4) : range.group(2));
            return s;
        }
        Matcher around = PLUS_MINUS.matcher(text);
        if (around.find()) {
            java.math.BigDecimal middle = new java.math.BigDecimal(around.group(1));
            java.math.BigDecimal delta = new java.math.BigDecimal(around.group(3));
            s.min = middle.subtract(delta).doubleValue();
            s.max = middle.add(delta).doubleValue();
            s.unit = unit(around.group(4) != null ? around.group(4) : around.group(2));
            return s;
        }
        return null;
    }

    private static Map<String, Object> item(String label, String spec, String result, String status, String why) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("parameter", label); // shown as printed, so "Loss on drying" is not renamed "Moisture"
        r.put("canonicalParameter", canonical(label));
        r.put("labelOnCoa", label);
        r.put("specification", spec);
        r.put("result", result);
        r.put("status", status);
        r.put("explanation", why);
        r.put("sourceLine", label + " | " + result + " | " + spec);
        return r;
    }

    private static void tag(Map<String, Object> row, Map<String, Object> certificate, int page) {
        row.put("page", page);
        row.put("grade", certificate.get("grade"));
        row.put("batchNumber", certificate.get("batchNumber"));
        row.put("certificate", label(certificate));
    }

    private static String label(Map<String, Object> c) {
        return (c.get("grade") == null ? "" : "Grade " + c.get("grade") + ", ")
                + (c.get("batchNumber") == null ? "page " + c.get("page") : "batch " + c.get("batchNumber"));
    }

    private static long count(List<Map<String, Object>> rows, String status) {
        return rows.stream().filter(r -> status.equals(r.get("status"))).count();
    }

    private static String overall(List<Map<String, Object>> rows) {
        if (count(rows, "FAIL") > 0) return "FAIL";
        return rows.isEmpty() || count(rows, "REVIEW") > 0 ? "REVIEW" : "PASS";
    }

    private static String first(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String canonical(String label) {
        for (Map.Entry<Pattern, String> e : ALIASES.entrySet()) {
            if (e.getKey().matcher(label).find()) return e.getValue();
        }
        return label;
    }

    private static String norm(String s) {
        return s.replaceAll("(?<![\\d.,])([1-9]\\d{0,2}),(?=\\d{3}(?!\\d))", "$1") // 1,000 -> 1000
                .replaceAll("(?i)(°|º|˚|\\bdeg\\.?)\\s*C\\b", "°C")
                .replace('\u00A0', ' ').replace('−', '-').replace('–', '-').replace('—', '-')
                .replace("≤", "<=").replace("≥", ">=").replaceAll("\\s+", " ").trim();
    }

    private static Set<String> variants(String spec) {
        // "White or almost white X" also accepts "White X" and "Almost white X".
        return new HashSet<>(Arrays.asList(clean(spec),
                clean(spec.replaceAll("(?i)\\b(\\w+) or almost \\1\\b", "$1")),
                clean(spec.replaceAll("(?i)\\b(\\w+) or (almost \\1)\\b", "$2"))));
    }

    private static String clean(String s) {
        return s.toLowerCase().replaceAll("[^a-z0-9]", "");
    }

    private static String unit(String u) {
        return u == null ? "" : u.replaceAll("\\s+", " ").trim();
    }

    private static String base(String u) {
        return u.startsWith("%") ? "%" : u.replace(" ", "").toLowerCase();
    }
}