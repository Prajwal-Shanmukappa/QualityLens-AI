
package com.qualitylens.backend.service;

import org.springframework.stereotype.Service;
import java.util.*;
import java.util.regex.*;

@Service
public class CoaAnalysisService {

    private final GeminiService geminiService;

    public CoaAnalysisService(GeminiService geminiService) {
        this.geminiService = geminiService;
    }

    private static final Map<String, List<String>> ALIASES =
            new LinkedHashMap<>();

    static {
        ALIASES.put("Assay", Arrays.asList("Assay"));
        ALIASES.put("pH", Arrays.asList("pH"));
        ALIASES.put("Moisture",
                Arrays.asList("Moisture", "Loss on drying", "LOD"));
        ALIASES.put("Appearance",
                Arrays.asList("Appearance", "Description"));
        ALIASES.put("Sulphated Ash",
                Arrays.asList("Sulphated ash"));
        ALIASES.put("Chloride", Arrays.asList("Chloride"));
        ALIASES.put("Impurity K", Arrays.asList("Impurity K"));
        ALIASES.put("Bulk Density", Arrays.asList("Bulk Density"));
    }

    private static final Pattern RANGE = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*%?\\s*(?:-|–|—|to)\\s*(\\d+(?:\\.\\d+)?)\\s*(%|ppm|ppb|g/ml|mg/ml)?",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern LIMIT = Pattern.compile(
            "(?i)(NMT|NLT|NOT MORE THAN|NOT LESS THAN|MAXIMUM|MINIMUM|MAX\\.?|MIN\\.?|<=|>=|<|>)\\s*[:=]?\\s*(\\d+(?:\\.\\d+)?)\\s*(%|ppm|ppb|g/ml|mg/ml|°C)?"
    );

    private static final Pattern NUMBER_UNIT = Pattern.compile(
            "(-?\\d+(?:\\.\\d+)?)\\s*(%|ppm|ppb|g/ml|mg/ml|°C)?",
            Pattern.CASE_INSENSITIVE
    );

    public Map<String, Object> analyzeText(String extractedText) {

        if (extractedText == null || extractedText.trim().isEmpty()) {
            return emptyAnalysis();
        }

        String normalized = extractedText
                .replace('\u00A0', ' ')
                .replace("−", "-");

        List<String> lines = Arrays.asList(
                normalized.split("\\r?\\n")
        );

        List<Map<String, Object>> results = new ArrayList<>();

        for (String parameter : ALIASES.keySet()) {
            results.add(analyzeParameter(parameter, lines));
        }

        int pass = 0;
        int fail = 0;
        int review = 0;

        for (Map<String, Object> item : results) {
            String status = String.valueOf(item.get("status"));

            if ("PASS".equals(status)) pass++;
            else if ("FAIL".equals(status)) fail++;
            else review++;
        }

        Map<String, Object> analysis = new LinkedHashMap<>();

        analysis.put("overallStatus",
                fail > 0 ? "FAIL" : review > 0 ? "REVIEW" : "PASS");
        analysis.put("totalParameters", results.size());
        analysis.put("passCount", pass);
        analysis.put("failCount", fail);
        analysis.put("reviewCount", review);
        analysis.put("parameters", results);

        try {
            analysis.put("aiSummary",
                    geminiService.analyzeText(extractedText));
        } catch (Exception e) {
            analysis.put("aiSummary",
                    "AI summary unavailable. Check Gemini API configuration.");
        }

        return analysis;
    }

    private Map<String, Object> analyzeParameter(
            String parameter, List<String> lines) {

        String specification = null;
        String resultValue = null;
        String sourceLine = "";
        String status = "REVIEW";
        String explanation = "Parameter requires verification.";

        boolean found = false;

        for (String line : lines) {

            String alias = findAlias(line, parameter);

            if (alias == null) continue;

            found = true;
            sourceLine = line.trim();

            String remaining = removeAlias(line, alias);

            if ("Appearance".equals(parameter)) {

                String[] appearance = extractAppearance(remaining);

                if (appearance != null) {
                    specification = appearance[0];
                    resultValue = appearance[1];
                    status = appearance[0].equalsIgnoreCase(
                            appearance[1]) ? "PASS" : "REVIEW";

                    explanation = "Appearance text compared with specification.";
                } else {
                    explanation =
                            "Appearance detected, but separate specification and result could not be verified.";
                }

                break;
            }

            Matcher limitMatcher = LIMIT.matcher(remaining);
            Matcher rangeMatcher = RANGE.matcher(remaining);

            int specEnd;

            if (limitMatcher.find()) {
                specification = limitMatcher.group().trim();
                specEnd = limitMatcher.end();

            } else if (rangeMatcher.find()) {
                specification = rangeMatcher.group().trim();
                specEnd = rangeMatcher.end();

            } else {
                explanation =
                        "Parameter detected, but specification was not identified.";
                continue;
            }

            // Result must be after the specification in the same row.
            String after = remaining.substring(specEnd).trim();

            Matcher numberMatcher = NUMBER_UNIT.matcher(after);

            String lastNumber = null;
            String lastUnit = null;

            while (numberMatcher.find()) {
                lastNumber = numberMatcher.group(1);
                lastUnit = numberMatcher.group(2);
            }

            if (lastNumber == null) {
                explanation =
                        "Specification detected, but result was not found in the same row.";
                continue;
            }

            resultValue = lastNumber
                    + (lastUnit == null ? "" : " " + lastUnit);

            status = compare(
                    parameter,
                    resultValue,
                    specification
            );

            explanation = "PASS".equals(status)
                    ? "Result meets the extracted specification."
                    : "FAIL".equals(status)
                    ? "Result is outside the extracted specification."
                    : "Human verification is required.";

            break;
        }

        if (!found) {
            specification = "Not present in document";
            resultValue = "Not present in document";
            status = "REVIEW";
            explanation =
                    "Parameter label was not found in extracted text. Confirm OCR completeness.";
        }

        Map<String, Object> item = new LinkedHashMap<>();

        item.put("parameter", parameter);
        item.put("specification",
                specification == null ? "Not identified" : specification);
        item.put("result",
                resultValue == null ? "Not identified" : resultValue);
        item.put("status", status);
        item.put("explanation", explanation);
        item.put("sourceLine", sourceLine);

        System.out.println("[COA] " + parameter
                + " | Specification: " + specification
                + " | Result: " + resultValue
                + " | Status: " + status);

        return item;
    }

    private String findAlias(String line, String parameter) {

        for (String alias : ALIASES.get(parameter)) {

            String regex = "(?i)(?<![A-Za-z])"
                    + Pattern.quote(alias)
                    + "(?![A-Za-z])";

            if (Pattern.compile(regex).matcher(line).find()) {
                return alias;
            }
        }

        return null;
    }

    private String removeAlias(String line, String alias) {

        return line.replaceFirst(
                "(?i)(?<![A-Za-z])"
                        + Pattern.quote(alias)
                        + "(?![A-Za-z])",
                " "
        ).trim();
    }

    private String[] extractAppearance(String text) {

        Matcher matcher = Pattern.compile(
                "(?i)(white\\s+or\\s+almost\\s+white\\s+crystalline\\s+powder)"
                        + "\\s+(white\\s+crystalline\\s+powder)"
        ).matcher(text);

        if (matcher.find()) {
            return new String[] {
                    matcher.group(1),
                    matcher.group(2)
            };
        }

        return null;
    }

    private String normalizeUnit(String unit) {

        if (unit == null) return "";

        String normalized = unit.toLowerCase().trim();

        if (normalized.equals("w/w")) return "%";
        if (normalized.equals("g/ml")) return "g/ml";

        return normalized;
    }

    private String compare(
            String parameter,
            String result,
            String specification) {

        try {
            Matcher resultMatcher = NUMBER_UNIT.matcher(result);

            if (!resultMatcher.find()) return "REVIEW";

            double actual =
                    Double.parseDouble(resultMatcher.group(1));

            String resultUnit = normalizeUnit(
                    resultMatcher.group(2));

            if ("pH".equalsIgnoreCase(parameter)
                    && (actual < 0 || actual > 14)) {
                return "REVIEW";
            }

            Matcher range = RANGE.matcher(specification);

            if (range.find()) {

                double min = Double.parseDouble(range.group(1));
                double max = Double.parseDouble(range.group(2));

                String specUnit = normalizeUnit(range.group(3));

                if (!unitsCompatible(specification, specUnit, resultUnit)) {
                    return "REVIEW";
                }

                if (min > max) return "REVIEW";

                return actual >= min && actual <= max
                        ? "PASS" : "FAIL";
            }

            Matcher limit = LIMIT.matcher(specification);

            if (limit.find()) {

                String operator = limit.group(1).toUpperCase();
                double value = Double.parseDouble(limit.group(2));

                String specUnit = normalizeUnit(limit.group(3));

                if (!unitsCompatible(specification, specUnit, resultUnit)) {
                    return "REVIEW";
                }

                if (Arrays.asList(
                        "NMT", "NOT MORE THAN", "MAXIMUM",
                        "MAX", "MAX.", "<=", "<"
                ).contains(operator)) {

                    return operator.equals("<")
                            ? (actual < value ? "PASS" : "FAIL")
                            : (actual <= value ? "PASS" : "FAIL");
                }

                if (Arrays.asList(
                        "NLT", "NOT LESS THAN", "MINIMUM",
                        "MIN", "MIN.", ">=", ">"
                ).contains(operator)) {

                    return operator.equals(">")
                            ? (actual > value ? "PASS" : "FAIL")
                            : (actual >= value ? "PASS" : "FAIL");
                }
            }

        } catch (Exception e) {
            return "REVIEW";
        }

        return "REVIEW";
    }

    private boolean unitsCompatible(
            String specification,
            String specUnit,
            String resultUnit) {

        if (specUnit.isEmpty() || resultUnit.isEmpty()) {
            return true;
        }

        // Percent and percentage by weight are equivalent.
        if (specification.toLowerCase().contains("w/w")
                && resultUnit.equals("%")) {
            return true;
        }

        return specUnit.equalsIgnoreCase(resultUnit);
    }

    private Map<String, Object> emptyAnalysis() {

        Map<String, Object> result = new LinkedHashMap<>();

        result.put("overallStatus", "REVIEW");
        result.put("totalParameters", 0);
        result.put("passCount", 0);
        result.put("failCount", 0);
        result.put("reviewCount", 0);
        result.put("parameters", new ArrayList<>());
        result.put("aiSummary", "No readable text was extracted.");

        return result;
    }
}
