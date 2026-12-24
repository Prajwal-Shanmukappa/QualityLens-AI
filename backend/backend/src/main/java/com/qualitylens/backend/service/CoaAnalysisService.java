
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
        ALIASES.put("Assay",
                Arrays.asList("Assay"));

        ALIASES.put("pH",
                Arrays.asList("pH"));

        ALIASES.put("Moisture",
                Arrays.asList("Moisture", "Loss on Drying",
                        "Loss on drying", "LOD"));

        ALIASES.put("Appearance",
                Arrays.asList("Appearance", "Description"));

        ALIASES.put("Sulphated Ash",
                Arrays.asList("Sulphated Ash", "Sulphated ash",
                        "Sulphated Residue"));

        ALIASES.put("Chloride",
                Arrays.asList("Chloride"));

        ALIASES.put("Impurity K",
                Arrays.asList("Impurity K"));

        ALIASES.put("Bulk Density",
                Arrays.asList("Bulk Density"));
    }

    private static final String UNIT =
            "%|ppm|ppb|g/ml|mg/ml|kg/m3";

    private static final Pattern RANGE = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(" + UNIT + ")?\\s*" +
            "(?:-|–|—|to)\\s*" +
            "(\\d+(?:\\.\\d+)?)\\s*(" + UNIT + ")?",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern LIMIT = Pattern.compile(
            "(NMT|NLT|NOT MORE THAN|NOT LESS THAN|" +
            "MAXIMUM|MINIMUM|MAX\\.?|MIN\\.?|<=|>=|<|>)" +
            "\\s*[:=]?\\s*(\\d+(?:\\.\\d+)?)\\s*(" +
            UNIT + ")?",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern NUMBER_UNIT = Pattern.compile(
            "(?<![A-Za-z])(-?\\d+(?:\\.\\d+)?)\\s*(" +
            UNIT + ")?",
            Pattern.CASE_INSENSITIVE
    );

    public Map<String, Object> analyzeText(String extractedText) {

        if (extractedText == null ||
                extractedText.trim().isEmpty()) {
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

            if ("PASS".equals(status)) {
                pass++;
            } else if ("FAIL".equals(status)) {
                fail++;
            } else {
                review++;
            }
        }

        Map<String, Object> analysis = new LinkedHashMap<>();

        analysis.put("overallStatus",
                fail > 0 ? "FAIL" : review > 0 ? "REVIEW" : "PASS");

        analysis.put("totalParameters", results.size());
        analysis.put("passCount", pass);
        analysis.put("failCount", fail);
        analysis.put("reviewCount", review);
        analysis.put("parameters", results);

        // Keep Gemini optional so a slow AI response does not
        // prevent the rule-based analysis from being returned.
        analysis.put("aiSummary",
                "Rule-based parameter analysis completed.");

        return analysis;
    }

    private Map<String, Object> analyzeParameter(
            String parameter, List<String> lines) {

        String specification = null;
        String resultValue = null;
        String sourceLine = "";
        String status = "REVIEW";
        String explanation;

        boolean found = false;

        for (String line : lines) {

            String alias = findAlias(line, parameter);

            if (alias == null) {
                continue;
            }

            found = true;
            sourceLine = line.trim();

            String remaining = removeAlias(line, alias);

            if ("Appearance".equals(parameter)) {

                String[] appearance = extractAppearance(remaining);

                if (appearance != null) {
                    specification = appearance[0];
                    resultValue = appearance[1];

                    status = normalizeAppearance(appearance[0])
                            .equals(normalizeAppearance(appearance[1]))
                            ? "PASS" : "REVIEW";

                    explanation = "Appearance specification and result compared.";
                } else {
                    explanation =
                            "Appearance was detected, but both values could not be separated reliably.";
                }

                return createResult(parameter, specification,
                        resultValue, status, explanation, sourceLine);
            }

            Matcher limitMatcher = LIMIT.matcher(remaining);
            Matcher rangeMatcher = RANGE.matcher(remaining);

            int specEnd;
            String specUnit;
            boolean isRange;

            if (limitMatcher.find()) {
                specification = limitMatcher.group().trim();
                specEnd = limitMatcher.end();
                specUnit = normalizeUnit(limitMatcher.group(3));
                isRange = false;

            } else if (rangeMatcher.find()) {
                specification = rangeMatcher.group().trim();
                specEnd = rangeMatcher.end();
                specUnit = normalizeUnit(
                        firstNonEmpty(
                                rangeMatcher.group(2),
                                rangeMatcher.group(4)
                        )
                );
                isRange = true;

            } else {
                explanation =
                        "Parameter label found, but its specification was not found in the same OCR row.";
                continue;
            }

            String after = remaining.substring(specEnd);

            String[] extracted = findResult(
                    after, specUnit, isRange
            );

            if (extracted == null) {
                explanation =
                        "Specification found, but no reliably associated result was found in the same OCR row.";
                continue;
            }

            resultValue = extracted[0];

            status = compare(
                    parameter, resultValue, specification
            );

            explanation = "PASS".equals(status)
                    ? "Result meets the extracted specification."
                    : "FAIL".equals(status)
                    ? "Result is outside the extracted specification."
                    : "Result requires human verification.";

            return createResult(parameter, specification,
                    resultValue, status, explanation, sourceLine);
        }

        if (!found) {
            specification = "Not present in document";
            resultValue = "Not present in document";

            explanation =
                    "The parameter label was not found in the extracted OCR text.";
        } else {
            explanation =
                    "The parameter was detected, but its own specification and result could not be reliably extracted.";
        }

        return createResult(parameter, specification,
                resultValue, status, explanation, sourceLine);
    }

    private String[] findResult(
            String text,
            String specificationUnit,
            boolean isRange) {

        Matcher matcher = NUMBER_UNIT.matcher(text);

        String selectedNumber = null;
        String selectedUnit = null;

        while (matcher.find()) {

            String number = matcher.group(1);
            String unit = normalizeUnit(matcher.group(2));

            // Prefer a result with the same unit as the specification.
            if (!specificationUnit.isEmpty()) {
                if (!specificationUnit.equals(unit)) {
                    continue;
                }
            }

            // Ignore bare digits when the specification has a unit.
            if (!specificationUnit.isEmpty() && unit.isEmpty()) {
                continue;
            }

            selectedNumber = number;
            selectedUnit = unit;
        }

        if (selectedNumber == null) {
            return null;
        }

        String value = selectedNumber +
                (selectedUnit.isEmpty() ? "" : " " + selectedUnit);

        return new String[]{value};
    }

    private String findAlias(String line, String parameter) {

        for (String alias : ALIASES.get(parameter)) {

            String regex = "(?i)(?<![A-Za-z])" +
                    Pattern.quote(alias) +
                    "(?![A-Za-z])";

            if (Pattern.compile(regex).matcher(line).find()) {
                return alias;
            }
        }

        return null;
    }

    private String removeAlias(String line, String alias) {

        return line.replaceFirst(
                "(?i)(?<![A-Za-z])" +
                        Pattern.quote(alias) +
                        "(?![A-Za-z])",
                " "
        ).trim();
    }

    private String[] extractAppearance(String text) {

        String cleaned = text
                .replaceAll("[|\\t]+", " ")
                .replaceAll("\\s+", " ")
                .trim();

        Matcher matcher = Pattern.compile(
                "(?i)(white\\s+or\\s+almost\\s+white\\s+" +
                "crystalline\\s+powder)" +
                "\\s+(white\\s+crystalline\\s+powder)"
        ).matcher(cleaned);

        if (matcher.find()) {
            return new String[]{
                    matcher.group(1).trim(),
                    matcher.group(2).trim()
            };
        }

        return null;
    }

    private String normalizeAppearance(String text) {
        return text.toLowerCase()
                .replaceAll("or\\s+almost", "")
                .replaceAll("[^a-z]", "");
    }

    private String normalizeUnit(String unit) {
        return unit == null ? "" : unit.toLowerCase().trim();
    }

    private String firstNonEmpty(String a, String b) {
        return a != null && !a.trim().isEmpty() ? a : b;
    }

    private String compare(
            String parameter,
            String result,
            String specification) {

        try {
            Matcher resultMatcher = NUMBER_UNIT.matcher(result);

            if (!resultMatcher.find()) {
                return "REVIEW";
            }

            double actual =
                    Double.parseDouble(resultMatcher.group(1));

            String resultUnit =
                    normalizeUnit(resultMatcher.group(2));

            if ("pH".equalsIgnoreCase(parameter) &&
                    (actual < 0 || actual > 14)) {
                return "REVIEW";
            }

            Matcher range = RANGE.matcher(specification);

            if (range.find()) {

                double min = Double.parseDouble(range.group(1));
                double max = Double.parseDouble(range.group(3));

                String unit = normalizeUnit(
                        firstNonEmpty(range.group(2), range.group(4))
                );

                if (min > max || !compatible(unit, resultUnit)) {
                    return "REVIEW";
                }

                return actual >= min && actual <= max
                        ? "PASS" : "FAIL";
            }

            Matcher limit = LIMIT.matcher(specification);

            if (limit.find()) {

                String operator = limit.group(1).toUpperCase();
                double value = Double.parseDouble(limit.group(2));
                String unit = normalizeUnit(limit.group(3));

                if (!compatible(unit, resultUnit)) {
                    return "REVIEW";
                }

                if ("pH".equalsIgnoreCase(parameter) &&
                        value > 14) {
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

    private boolean compatible(String spec, String actual) {
        return spec.isEmpty() || actual.isEmpty() ||
                spec.equalsIgnoreCase(actual);
    }

    private Map<String, Object> createResult(
            String parameter,
            String specification,
            String result,
            String status,
            String explanation,
            String sourceLine) {

        Map<String, Object> item = new LinkedHashMap<>();

        item.put("parameter", parameter);
        item.put("specification",
                specification == null ? "Not identified" : specification);
        item.put("result",
                result == null ? "Not identified" : result);
        item.put("status", status);
        item.put("explanation", explanation);
        item.put("sourceLine", sourceLine);

        System.out.println(
                "[COA] " + parameter +
                " | Specification: " + specification +
                " | Result: " + result +
                " | Status: " + status
        );

        return item;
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
