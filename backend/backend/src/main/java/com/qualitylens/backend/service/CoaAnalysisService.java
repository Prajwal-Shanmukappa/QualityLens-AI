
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
                Arrays.asList("Moisture", "Loss on Drying", "LOD"));
        ALIASES.put("Appearance",
                Arrays.asList("Appearance", "Description"));
        ALIASES.put("Sulphated Ash",
                Arrays.asList("Sulphated Ash", "Sulphated Residue"));
        ALIASES.put("Chloride", Arrays.asList("Chloride"));
        ALIASES.put("Impurity K", Arrays.asList("Impurity K"));
        ALIASES.put("Bulk Density", Arrays.asList("Bulk Density"));
    }

    private static final Pattern RANGE = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(%|ppm|ppb)?\\s*(?:-|–|—|to)\\s*(\\d+(?:\\.\\d+)?)\\s*(%|ppm|ppb)?",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern LIMIT = Pattern.compile(
            "(?i)(NMT|NLT|NOT MORE THAN|NOT LESS THAN|MAXIMUM|MINIMUM|MAX\\.?|MIN\\.?|<=|>=|<|>)\\s*[:=]?\\s*(\\d+(?:\\.\\d+)?)\\s*(%|ppm|ppb|g/ml|mg/ml)?"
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
        String explanation = "";

        boolean found = false;

        for (String line : lines) {

            String alias = findAlias(line, parameter);

            if (alias == null) continue;

            found = true;
            sourceLine = line.trim();

            String remaining = removeAlias(line, alias);

            if ("Appearance".equals(parameter)) {

                String[] values = extractAppearance(remaining);

                if (values != null) {
                    specification = values[0];
                    resultValue = values[1];

                    status = normalizeAppearance(values[0])
                            .equals(normalizeAppearance(values[1]))
                            ? "PASS" : "REVIEW";

                    explanation = "Appearance specification and observed result compared.";
                } else {
                    explanation =
                            "Appearance detected, but separate specification and result could not be reliably extracted.";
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
                        "Parameter label detected, but its specification could not be extracted.";
                continue;
            }

            String after = remaining.substring(specEnd).trim();

            Matcher numberMatcher = NUMBER_UNIT.matcher(after);

            if (!numberMatcher.find()) {
                explanation =
                        "Specification detected, but result was not found in the same row.";
                continue;
            }

            String number = numberMatcher.group(1);
            String unit = numberMatcher.group(2);

            resultValue = number
                    + (unit == null ? "" : " " + unit);

            status = compare(parameter, resultValue, specification);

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
                    "Parameter label was not found in the extracted text. Confirm OCR completeness.";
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

        String cleaned = text
                .replaceAll("[|\\t]+", " ")
                .replaceAll("\\s+", " ")
                .trim();

        Matcher matcher = Pattern.compile(
                "(?i)(white\\s+or\\s+almost\\s+white\\s+crystalline\\s+powder)"
                        + "\\s+(white\\s+crystalline\\s+powder)"
        ).matcher(cleaned);

        if (matcher.find()) {
            return new String[] {
                    matcher.group(1).trim(),
                    matcher.group(2).trim()
            };
        }

        return null;
    }

    private String normalizeAppearance(String text) {
        return text.toLowerCase()
                .replaceAll("[^a-z]", "");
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
                double max = Double.parseDouble(range.group(3));

                String firstUnit = normalizeUnit(range.group(2));
                String secondUnit = normalizeUnit(range.group(4));

                String specUnit = firstUnit.isEmpty()
                        ? secondUnit : firstUnit;

                if (!compatible(specUnit, resultUnit)) {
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

                if (!compatible(specUnit, resultUnit)) {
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

    private String normalizeUnit(String unit) {
        return unit == null ? "" : unit.toLowerCase().trim();
    }

    private boolean compatible(String specUnit, String resultUnit) {
        return specUnit.isEmpty()
                || resultUnit.isEmpty()
                || specUnit.equalsIgnoreCase(resultUnit);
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
