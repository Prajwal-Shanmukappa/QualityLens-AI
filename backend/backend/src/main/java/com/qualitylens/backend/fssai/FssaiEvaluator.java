package com.qualitylens.backend.fssai;

import java.util.*;
import java.util.regex.*;

/** Deterministic comparison. No AI and no framework code. */
public final class FssaiEvaluator {

    public static final String OK = "COMPLIANT", BAD = "NON-COMPLIANT", REVIEW = "REVIEW";

    /** A test row read from the certificate. */
    public record Row(String name, String specification, String result, double confidence) {}

    private static final Pattern VALUE = Pattern.compile(
            "(?i)^(<)?\\s*(\\d+(?:\\.\\d+)?)\\s*(%|ppm|mg\\s*/\\s*kg)?(?:\\s*(?:by\\s+(?:mass|weight)|w/w))?"
                    + "(?:\\s*\\(?on\\s+(?:a\\s+)?dry(?:\\s+(?:mass|weight|matter))?\\s+basis\\)?)?$");

    public static Map<String, Object> evaluate(List<FssaiRule> rules, List<Row> rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<Row> used = new HashSet<>();

        for (FssaiRule rule : rules) {
            List<Row> matches = rows.stream().filter(r -> matches(rule, r.name())).toList();
            used.addAll(matches);
            if (matches.size() != 1) {
                out.add(line(rule.parameter, "Not identified", rule, REVIEW, matches.isEmpty()
                        ? "Required by the standard but not found on the certificate."
                        : "More than one value was found for this parameter."));
                continue;
            }
            Row row = matches.get(0);
            String[] verdict = compare(rule, row);
            out.add(line(rule.parameter, row.result(), rule, verdict[0], verdict[1]));
        }
        for (Row row : rows) {
            if (!used.contains(row)) {
                out.add(line(row.name(), row.result(), null, REVIEW, "No verified FSSAI rule is loaded for this parameter."));
            }
        }

        long bad = count(out, BAD), review = count(out, REVIEW);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("overallStatus", bad > 0 ? BAD : review > 0 || out.isEmpty() ? REVIEW : OK);
        summary.put("compliantCount", count(out, OK));
        summary.put("nonCompliantCount", bad);
        summary.put("reviewCount", review);
        summary.put("parameters", out);
        summary.put("notAssessed", List.of("Contaminants and residues", "Food additives",
                "Microbiological requirements", "Labelling and packaging", "Sieve or granularity tests"));
        return summary;
    }

    static String[] compare(FssaiRule rule, Row row) {
        String text = row.result() == null ? "" : row.result().trim();
        if (text.isEmpty()) return new String[]{REVIEW, "The result is missing."};
        if (row.confidence() < 70) return new String[]{REVIEW, "Low-confidence OCR reading; check the scan."};
        Matcher m = VALUE.matcher(text);
        if (!m.matches()) return new String[]{REVIEW, "The result is not a single clear value."};
        if (m.group(3) == null) return new String[]{REVIEW, "The unit is missing."};
        String unit = m.group(3).equals("%") ? "%" : "mg/kg"; // ppm equals mg/kg by mass
        if (!unit.equals(rule.unit)) return new String[]{REVIEW, "The unit differs from the rule (" + rule.unit + ")."};
        String context = (row.name() + " " + row.specification() + " " + text).toLowerCase();
        if (rule.dryBasis && !context.matches("(?s).*\\bdry\\b.*")) {
            return new String[]{REVIEW, "The limit is on a dry basis, but the certificate does not state the basis."};
        }
        double value = Double.parseDouble(m.group(2));
        boolean max = rule.operator.equals("MAX");
        if (m.group(1) != null) {
            return max && value <= rule.limit
                    ? new String[]{OK, "Reported below a value that is within the maximum."}
                    : new String[]{REVIEW, "A 'less than' result cannot settle this limit."};
        }
        boolean ok = max ? value <= rule.limit : value >= rule.limit;
        return new String[]{ok ? OK : BAD, rule.parameter + " " + text + (ok ? " meets" : " fails")
                + (max ? " the maximum of " : " the minimum of ") + rule.limit + " " + rule.unit + "."};
    }

    private static boolean matches(FssaiRule rule, String name) {
        String clean = name.toLowerCase().replace("hci", "hcl").replaceAll("\\(.*?\\)", " ")
                .replaceAll(",?\\s*(%|by mass|by weight|on dry (mass |weight |matter )?basis)", " ")
                .replaceAll("\\s+", " ").trim();
        return clean.equals(rule.parameter.toLowerCase()) || (rule.aliases != null && rule.aliases.contains(clean));
    }

    private static Map<String, Object> line(String parameter, String actual, FssaiRule rule, String status, String why) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("parameter", parameter);
        m.put("actualValue", actual);
        m.put("permittedLimit", rule == null ? "" : (rule.operator.equals("MAX") ? "Not more than " : "Not less than ")
                + rule.limit + (rule.dryBasis ? " (dry basis)" : ""));
        m.put("unit", rule == null ? "" : rule.unit);
        m.put("status", status);
        m.put("reference", rule == null ? "" : "Reg. " + rule.clause + ", " + rule.version);
        m.put("regulation", rule == null ? "" : rule.regulation);
        m.put("sourceUrl", rule == null ? "" : rule.sourceUrl);
        m.put("lastVerified", rule == null ? "" : rule.lastVerified);
        m.put("explanation", why);
        return m;
    }

    private static long count(List<Map<String, Object>> rows, String status) {
        return rows.stream().filter(r -> status.equals(r.get("status"))).count();
    }
}