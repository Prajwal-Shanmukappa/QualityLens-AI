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
    private static final String UNIT = "(?:%(?:\\s*(?:w/w|w/v|v/v))?|ppm|ppb|g/ml|g/cm3|mg/kg|mg/g|cfu/g|°\\s*C)";

    private static final Pattern RANGE = Pattern.compile(
            "(?i)(?<![\\w.])(" + NUM + ")\\s*(" + UNIT + ")?\\s*(?:-|\\bto\\b)\\s*(" + NUM + ")\\s*(" + UNIT + ")?");
    private static final Pattern LIMIT = Pattern.compile(
            "(?i)(?<![A-Za-z])(NMT|NLT|Not more than|Not less than|not greater than|Maximum|Minimum|Max\\.?|Min\\.?|<=|>=|<|>)"
                    + "\\s*[:=]?\\s*(" + NUM + ")\\s*(" + UNIT + ")?");
    private static final Pattern VALUE = Pattern.compile(
            "(?i)^([<>])?\\s*(" + NUM + ")\\s*(" + UNIT + ")?\\.?$");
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
                Map<String, Object> result = evaluate(row);
                tag(result, certificate, page.getNumber());
                rows.add(result);
            }
            // Never let a page disappear silently.
            if (page.getRows().isEmpty()) {
                Map<String, Object> missing = item("Page " + page.getNumber(), "Not identified", "Not identified",
                        "REVIEW", page.isScanned()
                                ? "Scanned page: table values are not read automatically. Check it by eye."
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

    private Map<String, Object> evaluate(PdfTextExtractionService.Row row) {
        String label = row.getName();
        String section = row.getSection().replaceFirst("^[A-Z]\\.\\s*", "").replaceFirst("\\s*\\(.*\\)$", "");
        if (label.matches("(?i)^(Test|Result)\\b.*") && !section.isEmpty()) label = section + " - " + label;

        String spec = norm(row.getSpecification());
        String result = norm(row.getResult());
        String name = canonical(label);
        String shownSpec = spec.isEmpty() ? "Not identified" : spec;
        String shownResult = result.isEmpty() ? "Not identified" : result;

        if (spec.isEmpty() || result.isEmpty()) {
            return item(label, shownSpec, shownResult, "REVIEW", "The specification or result cell is empty.");
        }

        // Pass/fail wording
        String words = result.toLowerCase().replaceAll("[^a-z ]", " ").trim();
        if (words.matches(".*\\b(not|fail|fails|failed)\\b.*(compl|conform|pass).*") || words.matches("fails?|failed")) {
            return item(label, shownSpec, shownResult, "FAIL", "The certificate reports this test as not met.");
        }
        if (words.matches("((complies|conforms|passes|passed|pass)\\s*)+")) {
            return item(label, shownSpec, shownResult, "PASS", "Verdict as declared on the certificate.");
        }

        Matcher value = VALUE.matcher(result);
        if (!value.matches()) {
            if (result.matches("(?i)not detected|n\\.?d\\.?")) {
                Spec limits = limits(spec);
                boolean ok = limits != null && limits.max != null && limits.min == null;
                return item(label, shownSpec, shownResult, ok ? "PASS" : "REVIEW",
                        ok ? "Not detected against an upper limit." : "Cannot compare 'Not Detected' with this limit.");
            }
            boolean same = variants(spec).contains(clean(result));
            return item(label, shownSpec, shownResult, same ? "PASS" : "REVIEW",
                    same ? "Description matches the specification." : "Wording differs; compare by eye.");
        }

        Spec s = limits(spec);
        if (s == null) {
            return item(label, shownSpec, shownResult, "REVIEW", "No numeric limit could be read.");
        }
        String sign = value.group(1);
        double actual = Double.parseDouble(value.group(2));
        String unit = unit(value.group(3));

        if (!base(s.unit).equals(base(unit))) {
            return item(label, shownSpec, shownResult, "REVIEW",
                    "Unit missing or different (specification '" + s.unit + "', result '" + unit + "').");
        }
        if (s.min != null && s.max != null && s.min > s.max) {
            return item(label, shownSpec, shownResult, "REVIEW", "Lower limit is above upper limit.");
        }
        for (Double n : new Double[]{actual, s.min, s.max}) {
            if (n == null) continue;
            if (name.equals("pH") && n > 14) {
                return item(label, shownSpec, shownResult, "REVIEW", "pH must be between 0 and 14.");
            }
            if (base(unit).equals("%") && n > (name.equals("Assay") ? 120 : 100)) {
                return item(label, shownSpec, shownResult, "REVIEW", "Impossible percentage.");
            }
        }

        if (sign != null) {
            // "<x" means the true value is below x, so it meets an upper limit of x or more.
            boolean ok = sign.equals("<") && s.max != null && s.min == null && actual <= s.max;
            return item(label, shownSpec, shownResult, ok ? "PASS" : "REVIEW",
                    ok ? "Reported bound is within the upper limit." : "A bound result cannot settle this limit.");
        }

        boolean ok = (s.min == null || (s.strictMin ? actual > s.min : actual >= s.min))
                && (s.max == null || (s.strictMax ? actual < s.max : actual <= s.max));
        return item(label, shownSpec, shownResult, ok ? "PASS" : "FAIL",
                name + " " + shownResult + (ok ? " meets " : " is outside ") + shownSpec + ".");
    }

    private Spec limits(String text) {
        Spec s = new Spec();
        Matcher range = RANGE.matcher(text);
        if (range.find()) {
            s.min = Double.parseDouble(range.group(1));
            s.max = Double.parseDouble(range.group(3));
            s.unit = unit(range.group(4) != null ? range.group(4) : range.group(2));
            return s;
        }
        // Handles one limit, or two: "NLT 9.0 % and NMT 12.0 %".
        Matcher limit = LIMIT.matcher(text);
        while (limit.find()) {
            String op = limit.group(1).toLowerCase();
            double n = Double.parseDouble(limit.group(2));
            if (op.equals("nlt") || op.startsWith("not less") || op.startsWith("min") || op.startsWith(">")) {
                s.min = n;
                s.strictMin = op.equals(">");
            } else {
                s.max = n;
                s.strictMax = op.equals("<");
            }
            if (limit.group(3) != null) s.unit = unit(limit.group(3));
        }
        return s.min == null && s.max == null ? null : s;
    }

    private static Map<String, Object> item(String label, String spec, String result, String status, String why) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("parameter", canonical(label));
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
        return s.replace('\u00A0', ' ').replace('−', '-').replace('–', '-').replace('—', '-')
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