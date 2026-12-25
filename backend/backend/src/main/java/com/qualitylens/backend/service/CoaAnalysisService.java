package com.qualitylens.backend.service;

import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a CoA one table row at a time. Expects the text from
 * PdfTextExtractionService, where each table row is on one line.
 * Anything that cannot be compared with confidence is REVIEW, never PASS.
 */
@Service
public class CoaAnalysisService {

    private static final String NUM = "\\d+(?:\\.\\d+)?";
    private static final String UNIT =
            "(?:%(?:\\s*(?:w/w|w/v|v/v))?|ppm|ppb|g/ml|g/cm3|mg/kg|mg/g|cfu/g|°\\s*C)";
    private static final String COMPARATOR =
            "(?:NMT|NLT|Not more than|Not less than|not greater than|Maximum|Minimum|Max\\.?|Min\\.?|<=|>=|<|>)";

    private static final Pattern RANGE = Pattern.compile(
            "(?i)(?<![\\w.])(" + NUM + ")\\s*(" + UNIT + ")?\\s*(?:-|\\bto\\b)\\s*("
                    + NUM + ")\\s*(" + UNIT + ")?(?:\\s*of\\s+\\S+)?");
    private static final Pattern LIMIT = Pattern.compile(
            "(?i)(?<![A-Za-z])(" + COMPARATOR + ")\\s*[:=]?\\s*(" + NUM + ")\\s*(" + UNIT + ")?");

    // The result is whatever closes the line.
    private static final Pattern END_RESULT = Pattern.compile(
            "(?i)(?:^|\\s)((?:[<>]\\s*)?" + NUM + "\\s*(?:" + UNIT + ")?|Not Detected|N\\.?D\\.?"
                    + "|Does not compl(?:y|ies)|Not compl(?:ying|ies)|Non[- ]?compliant|Fails|Complies|Conforms)\\.?$");
    private static final Pattern VALUE = Pattern.compile(
            "(?i)([<>])?\\s*(" + NUM + ")\\s*(" + UNIT + ")?");

    private static final Pattern SUB_RESULT = Pattern.compile("(?i)^Result\\s*-\\s*([A-Z])\\b.*");

    /** Always listed, even when the CoA has no such row. Edit to suit the product. */
    private static final List<String> EXPECTED = Arrays.asList(
            "Assay", "pH", "Moisture", "Appearance", "Sulphated Ash",
            "Chloride", "Impurity K", "Bulk Density");

    /** Label on the CoA -> standard name. First match wins. */
    private static final Map<Pattern, String> ALIASES = new LinkedHashMap<>();

    private static void alias(String regex, String name) {
        ALIASES.put(Pattern.compile(regex), name);
    }

    static {
        alias("(?i)\\b(description|appearance)\\b", "Appearance");
        alias("(?i)\\b(loss on drying|moisture|water content|water by)\\b|^water\\b(?!.*soluble)|\\bLOD\\b", "Moisture");
        alias("(?i)\\bchlorides?\\b(?!.*soluble)", "Chloride");
        alias("(?i)\\b(sulph?ated ash|residue on ignition)\\b", "Sulphated Ash");
        alias("(?i)\\bassay\\b", "Assay");
        alias("\\bpH\\b", "pH"); // case-sensitive: "Ph. Eur." is not pH
        alias("(?i)\\bheavy metals?\\b", "Heavy Metals");
        alias("(?i)\\bbulk density\\b", "Bulk Density");
    }

    /** Letterhead and header lines that end in a number but are not tests. */
    private static final Pattern METADATA = Pattern.compile(
            "(?i)\\b(tel|telephone|phone|mobile|fax|e-?mail|address|batch\\s*(no|number|size)|lot\\s*(no|number)"
                    + "|(mfg|mfd|manufacturing|retest|re-test|exp|expiry)\\.?\\s*(month|date)"
                    + "|date of \\w+|a\\.?r\\.?\\s*no|product code|name of product)\\b|@|\\+\\d{2}[\\s-]?\\d");

    /** Where specification wording starts inside a parameter label. */
    private static final Pattern SPEC_WORD = Pattern.compile(
            "(?i)[\\s(\\[:,-]+(NMT\\b|NLT\\b|Not more than\\b|Not less than\\b|Maximum\\b|Minimum\\b"
                    + "|Max\\b\\.?|Min\\b\\.?|Limits?(?=\\s*(?:[:=<>\\d]|$)))");

    private static final Pattern PAGE_MARKER = Pattern.compile("(?m)^===== PAGE (\\d+) =====$");

    public Map<String, Object> analyzeText(String extractedText) {
        List<Map<String, Object>> results = new ArrayList<>();
        if (extractedText != null) {
            // Each page is parsed and tagged separately, so sub-certificates are never merged.
            Matcher marker = PAGE_MARKER.matcher(extractedText);
            int page = 1;
            int from = 0;
            while (marker.find()) {
                parsePage(extractedText.substring(from, marker.start()), page, results);
                page = Integer.parseInt(marker.group(1));
                from = marker.end();
            }
            parsePage(extractedText.substring(from), page, results);
        }

        for (String expected : EXPECTED) {
            if (results.stream().noneMatch(r -> expected.equals(r.get("parameter")))) {
                results.add(row(expected, "Not present in document", "Not present in document",
                        "", "", "REVIEW", "No row for this parameter was found.", ""));
            }
        }

        long pass = results.stream().filter(r -> "PASS".equals(r.get("status"))).count();
        long fail = results.stream().filter(r -> "FAIL".equals(r.get("status"))).count();
        long review = results.size() - pass - fail;

        Map<String, Object> analysis = new LinkedHashMap<>();
        analysis.put("overallStatus",
                fail > 0 ? "FAIL" : (review > 0 || pass == 0) ? "REVIEW" : "PASS");
        analysis.put("totalParameters", results.size());
        analysis.put("passCount", (int) pass);
        analysis.put("failCount", (int) fail);
        analysis.put("reviewCount", (int) review);
        analysis.put("parameters", results);
        analysis.put("aiSummary", "Rule-based parameter analysis completed.");
        return analysis;
    }

    private void parsePage(String text, int page, List<Map<String, Object>> results) {
        List<Map<String, Object>> found = new ArrayList<>();
        parse(text, found);
        boolean ocr = text.trim().startsWith(PdfTextExtractionService.OCR_MARKER);
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> r : found) {
            // Drop only exact repeats on the same page.
            if (!seen.add(r.get("labelOnCoa") + "|" + r.get("specification") + "|" + r.get("result"))) continue;
            // OCR can lose decimal points or whole rows, so it never decides PASS or FAIL on its own.
            if (ocr && !"REVIEW".equals(r.get("status"))) {
                r.put("status", "REVIEW");
                r.put("explanation", "Read by OCR from a scanned page; please verify. " + r.get("explanation"));
            }
            r.put("page", page);
            results.add(r);
        }
    }

    private void parse(String text, List<Map<String, Object>> results) {
        List<String> lines = new ArrayList<>();
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.replace('\u00A0', ' ')
                    .replace('−', '-').replace('–', '-').replace('—', '-')
                    .replace("≤", "<=").replace("≥", ">=")
                    .replaceAll("\\s+", " ").trim();
            if (!line.isEmpty()) lines.add(line);
        }

        // Only read below the table header, so header fields are not treated as tests.
        int start = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).matches("(?i).*\\bSpecification\\b.*\\bResult\\b.*")) {
                start = i + 1;
                break;
            }
        }

        String section = null;
        for (int i = start; i < lines.size(); i++) {
            String line = lines.get(i).replaceFirst("^\\d{1,2}\\s+(?=[A-Za-z])", "");
            String previous = i > start ? lines.get(i - 1) : "";
            String next = i + 1 < lines.size() ? lines.get(i + 1) : "";
            if (METADATA.matcher(line).find()) continue; // before any comparison

            if (line.contains("Melting Point") || line.startsWith("Particle Size")) section = line;

            Matcher end = END_RESULT.matcher(line);
            if (!end.find()) {
                Matcher description = Pattern.compile(
                        "^(?:Description|Appearance)\\s+(.+)\\s+([A-Z][^A-Z]*)$").matcher(line);
                if (description.matches()) {
                    results.add(textRow("Appearance", description.group(1), description.group(2)));
                }
                continue;
            }

            String value = end.group(1).trim();
            String head = line.substring(0, end.start()).trim();
            boolean verdict = value.matches("(?i).*(compl|conform|fails).*");

            Matcher sub = SUB_RESULT.matcher(line);
            if (sub.matches()) {
                String name = (section == null ? "" : section.replaceFirst("^[A-Z]\\.\\s*", "") + " ")
                        + "(Result " + sub.group(1).toUpperCase() + ")";
                String block = previous + " " + next;
                results.add(numericRow(name, find(block), value, block));
                continue;
            }

            // Wrapped specification text belonging to a neighbouring "Result- X" row.
            if (SUB_RESULT.matcher(next).matches() || SUB_RESULT.matcher(previous).matches()) {
                if (head.isEmpty() || line.matches("(?i).*(obtained|determination|difference).*")
                        || RANGE.matcher(line).matches()) continue;
            }

            Spec spec = find(head);
            if (spec != null) {
                String name = head.substring(0, spec.start).trim();
                if (name.isEmpty()) { // label wrapped around the values
                    name = previous + (previous.contains("(") && !previous.contains(")") ? " " + next : "");
                }
                if (verdict) {
                    results.add(verdictRow(name, head.substring(spec.start), value));
                } else {
                    results.add(numericRow(name, spec, value, line));
                }
            } else if (verdict) {
                if (head.matches("(?i).*infrared.*") && !previous.isEmpty()) {
                    results.add(verdictRow(head, previous + " " + next, value));
                } else if (head.matches("(?i).*soluble.*")) {
                    results.add(verdictRow("Solubility", head.replaceFirst("^Solubility\\s+", ""), value));
                } else {
                    results.add(verdictRow(head, "Not identified", value));
                }
            } else if (!head.isEmpty() && !line.matches("(?i)^(page|date)\\b.*")) {
                // A row that ends in a value but has no readable limit is shown, not dropped.
                results.add(row(head, "Not identified", value, "", "", "REVIEW",
                        "No specification limit could be read for this row.", line));
            }
        }
    }

    private static final class Spec {
        Double min, max;
        boolean strictMin, strictMax;
        String unit = "", display;
        int start;
    }

    private Spec find(String text) {
        Matcher m = RANGE.matcher(text);
        if (m.find()) {
            Spec s = new Spec();
            s.min = Double.parseDouble(m.group(1));
            s.max = Double.parseDouble(m.group(3));
            String low = unit(m.group(2));
            String high = unit(m.group(4));
            s.unit = high.isEmpty() ? low : high;
            if (!low.isEmpty() && !high.isEmpty() && !base(low).equals(base(high))) s.unit = "mixed";
            s.display = m.group(1) + " - " + m.group(3) + (s.unit.isEmpty() ? "" : " " + s.unit);
            s.start = m.start();
            return s;
        }
        m = LIMIT.matcher(text);
        if (m.find()) {
            Spec s = new Spec();
            String op = m.group(1).toLowerCase();
            double limit = Double.parseDouble(m.group(2));
            if (op.equals("nlt") || op.startsWith("not less") || op.startsWith("min") || op.startsWith(">")) {
                s.min = limit;
                s.strictMin = op.equals(">");
            } else {
                s.max = limit;
                s.strictMax = op.equals("<");
            }
            s.unit = unit(m.group(3));
            s.display = m.group(1) + " " + m.group(2) + (s.unit.isEmpty() ? "" : " " + s.unit);
            s.start = m.start();
            return s;
        }
        return null;
    }

    private Map<String, Object> numericRow(String label, Spec spec, String value, String source) {
        String name = canonical(label);
        if (spec == null) {
            return row(label, "Not identified", value, "", "", "REVIEW",
                    "No specification limit could be read for this row.", source);
        }
        if (value.matches("(?i)not detected|n\\.?d\\.?")) {
            boolean upperOnly = spec.max != null && spec.min == null;
            return row(label, spec.display, value, spec.unit, "", upperOnly ? "PASS" : "REVIEW",
                    upperOnly ? "Reported as not detected against an upper limit."
                            : "'Not Detected' cannot be checked against a lower limit.", source);
        }

        Matcher m = VALUE.matcher(value);
        if (!m.matches()) {
            return row(label, spec.display, value, spec.unit, "", "REVIEW",
                    "The result is not a number.", source);
        }
        String sign = m.group(1);
        double actual = Double.parseDouble(m.group(2));
        String unit = unit(m.group(3));
        String shown = (sign == null ? "" : sign) + m.group(2) + (unit.isEmpty() ? "" : " " + unit);

        String problem = sanity(name, spec, actual, unit);
        if (problem != null) {
            return row(label, spec.display, shown, spec.unit, unit, "REVIEW", problem, source);
        }

        boolean ok = (spec.min == null || (spec.strictMin ? actual > spec.min : actual >= spec.min))
                && (spec.max == null || (spec.strictMax ? actual < spec.max : actual <= spec.max));

        if (sign != null) { // "<0.05" is a bound, not a measured value
            ok = sign.equals("<") && spec.min == null && actual <= spec.max;
            return row(label, spec.display, shown, spec.unit, unit, ok ? "PASS" : "REVIEW",
                    "The result is reported as a bound.", source);
        }

        return row(label, spec.display, shown, spec.unit, unit, ok ? "PASS" : "FAIL",
                name + " result " + shown + (ok ? " meets " : " is outside ") + spec.display + ".", source);
    }

    private String sanity(String name, Spec spec, double actual, String unit) {
        if (!base(spec.unit).equals(base(unit))) {
            return "Units differ or are missing (specification '" + spec.unit + "', result '" + unit + "').";
        }
        if (spec.min != null && spec.max != null && spec.min > spec.max) {
            return "The lower limit is above the upper limit.";
        }
        double[] numbers = {actual, spec.min == null ? actual : spec.min, spec.max == null ? actual : spec.max};
        for (double n : numbers) {
            if (name.equals("pH") && (n < 0 || n > 14)) return "pH must be between 0 and 14.";
            // Assay limits above 100 % are normal.
            double ceiling = name.equals("Assay") ? 120 : 100;
            if (base(unit).equals("%") && n > ceiling) return "Impossible percentage: " + n + ".";
        }
        if (name.equals("Assay") && !base(unit).equals("%")) {
            return "Assay is expected as a percentage; check this row.";
        }
        return null;
    }

    private Map<String, Object> textRow(String name, String spec, String result) {
        // "White or almost white X" accepts "White X" and "Almost white X".
        boolean ok = clean(result).equals(clean(spec))
                || clean(result).equals(clean(spec.replaceAll("(?i)\\b(\\w+) or almost \\1\\b", "$1")))
                || clean(result).equals(clean(spec.replaceAll("(?i)\\b(\\w+) or (almost \\1)\\b", "$2")));
        return row(name, spec, result, "", "", ok ? "PASS" : "REVIEW",
                ok ? "The description matches the specification."
                        : "Wording differs; please compare manually.", name + " " + spec + " " + result);
    }

    private Map<String, Object> verdictRow(String name, String spec, String verdict) {
        boolean ok = verdict.matches("(?i)complies|conforms");
        return row(name, spec, verdict, "", "", ok ? "PASS" : "FAIL",
                "Verdict as declared on the CoA: " + verdict + ".", name + " " + spec + " " + verdict);
    }

    private Map<String, Object> row(String label, String spec, String result, String specUnit,
                                    String resultUnit, String status, String explanation, String source) {
        String parameter = canonical(label);
        Matcher word = SPEC_WORD.matcher(label);
        if (word.find() && word.start() > 0) {
            if (spec.equals("Not identified")) spec = label.substring(word.start(1)).trim();
            if (parameter.equals(label)) parameter = label.substring(0, word.start()).trim();
            label = label.substring(0, word.start()).trim();
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("parameter", parameter);
        r.put("labelOnCoa", label);
        r.put("specification", spec);
        r.put("specificationUnit", specUnit);
        r.put("result", result);
        r.put("resultUnit", resultUnit);
        r.put("status", status);
        r.put("explanation", explanation);
        r.put("sourceLine", source);
        return r;
    }

    private static String canonical(String label) {
        for (Map.Entry<Pattern, String> e : ALIASES.entrySet()) {
            if (e.getKey().matcher(label).find()) return e.getValue();
        }
        return label;
    }

    private static String unit(String u) {
        return u == null ? "" : u.replaceAll("(?i)%\\s*(?=[wv]/)", "% ").replaceAll("°\\s*", "°").trim();
    }

    private static String base(String u) {
        return u.startsWith("%") ? "%" : u.toLowerCase();
    }

    private static String clean(String s) {
        return s.toLowerCase().replaceAll("[^a-z0-9]", "");
    }
}