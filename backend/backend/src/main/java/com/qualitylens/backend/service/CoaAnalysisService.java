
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
                Arrays.asList("Moisture", "Loss on Drying", "LOD"));

        ALIASES.put("Appearance",
                Arrays.asList("Appearance", "Description"));

        ALIASES.put("Sulphated Ash",
                Arrays.asList("Sulphated Ash", "Sulphated Residue"));

        ALIASES.put("Chloride",
                Arrays.asList("Chloride"));

        ALIASES.put("Impurity K",
                Arrays.asList("Impurity K"));

        ALIASES.put("Bulk Density",
                Arrays.asList("Bulk Density"));
    }

    private static final String UNIT =
            "%|ppm|ppb|g/ml|mg/ml|kg/m3|°C";

    private static final Pattern RANGE = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(" + UNIT + ")?\\s*" +
            "(?:-|–|—|to)\\s*" +
            "(\\d+(?:\\.\\d+)?)\\s*(" + UNIT + ")?",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern LIMIT = Pattern.compile(
            "(?i)(NMT|NLT|NOT MORE THAN|NOT LESS THAN|" +
            "MAXIMUM|MINIMUM|MAX\\.?|MIN\\.?|<=|>=|<|>)" +
            "\\s*[:=]?\\s*(\\d+(?:\\.\\d+)?)\\s*(" +
            UNIT + ")?"
    );

    private static final Pattern NUMBER_UNIT = Pattern.compile(
            "(-?\\d+(?:\\.\\d+)?)\\s*(" + UNIT + ")?",
            Pattern.CASE_INSENSITIVE
    );

    public Map<String, Object> analyzeText(String extractedText) {

        if (extractedText == null ||
                extractedText.trim().isEmpty()) {
            return emptyAnalysis();
        }

        String normalized = extractedText
                .replace('\u00A0', ' ')
                .replace("−", "-")
                .replace("–", "–");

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

        try {
            analysis.put(
                    "aiSummary",
                    geminiService.analyzeText(extractedText)
            );
        } catch (Exception e) {
            analysis.put(
                    "aiSummary",
                    "AI summary unavailable. Check Gemini API configuration."
            );
        }

        return analysis;
    }

    private Map<String, Object> analyzeParameter(
            String parameter,
            List<String> lines) {

        String specification = null;
        String resultValue = null;
        String sourceLine = "";

        String status = "REVIEW";
        String explanation = "Human verification is required.";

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

                String[] appearance =
                        extractAppearance(remaining);

                if (appearance != null) {

                    specification = appearance[0];
                    resultValue = appearance[1];

                    String expected =
                            normalizeAppearance(appearance[0]);

                    String observed =
                            normalizeAppearance(appearance[1]);

                    status = expected.equals(observed)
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

            int specificationEnd;

            boolean isRange = false;

            if (limitMatcher.find()) {

                specification = limitMatcher.group().trim();
                specificationEnd = limitMatcher.end();

            } else if (rangeMatcher.find()) {

                specification = rangeMatcher.group().trim();
                specificationEnd = rangeMatcher.end();
                isRange = true;

            } else {

                explanation =
                        "Parameter detected, but specification could not be extracted.";

                continue;
            }

            String afterSpecification =
                    remaining.substring(specificationEnd).trim();

            String selectedNumber = null;
            String selectedUnit = null;

            Matcher numberMatcher =
                    NUMBER_UNIT.matcher(afterSpecification);

            if (isRange) {

                Matcher range = RANGE.matcher(specification);

                if (!range.find()) {
                    continue;
                }

                double minimum =
                        Double.parseDouble(range.group(1));

                double maximum =
                        Double.parseDouble(range.group(3));

                String specificationUnit =
                        firstNonEmpty(range.group(2), range.group(4));

                // Select a result within the specified range.
                while (numberMatcher.find()) {

                    double candidate =
                            Double.parseDouble(numberMatcher.group(1));

                    if (candidate >= minimum &&
                            candidate <= maximum) {

                        selectedNumber = numberMatcher.group(1);
                        selectedUnit = numberMatcher.group(2);
                    }
                }

                if (selectedNumber == null) {
                    explanation =
                            "No result matching the specification range was found.";
                    continue;
                }

            } else {

                // For NMT/NLT specifications, use the first result
                // after the specification in the same OCR row.
                if (numberMatcher.find()) {
                    selectedNumber = numberMatcher.group(1);
                    selectedUnit = numberMatcher.group(2);
                }

                if (selectedNumber == null) {
                    explanation =
                            "Specification found, but result was not found in the same row.";
                    continue;
                }
            }

            resultValue = selectedNumber +
                    (selectedUnit == null ? "" : " " + selectedUnit);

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

            specification = "Not present in extracted text";
            resultValue = "Not present in extracted text";

            status = "REVIEW";

            explanation =
                    "Parameter label was not found in OCR text. Verify the original document before confirming absence.";
        }

        Map<String, Object> item = new LinkedHashMap<>();

        item.put("parameter", parameter);

        item.put("specification",
                specification == null
                        ? "Not identified" : specification);

        item.put("result",
                resultValue == null
                        ? "Not identified" : resultValue);

        item.put("status", status);
        item.put("explanation", explanation);
        item.put("sourceLine", sourceLine);

        System.out.println(
                "[COA] " + parameter +
                " | Specification: " + specification +
                " | Result: " + resultValue +
                " | Status: " + status
        );

        return item;
    }

    private String findAlias(
            String line,
            String parameter) {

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

    private String removeAlias(
            String line,
            String alias) {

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
                .replaceAll("\\bor\\s+almost\\b", "")
                .replaceAll("[^a-z]", "");
    }

    private String firstNonEmpty(String first, String second) {

        if (first != null && !first.trim().isEmpty()) {
            return first;
        }

        return second;
    }

    private String normalizeUnit(String unit) {

        return unit == null
                ? ""
                : unit.toLowerCase().trim();
    }

    private String compare(
            String parameter,
            String result,
            String specification) {

        try {

            Matcher resultMatcher =
                    NUMBER_UNIT.matcher(result);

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

                double minimum =
                        Double.parseDouble(range.group(1));

                double maximum =
                        Double.parseDouble(range.group(3));

                String specificationUnit =
                        normalizeUnit(
                                firstNonEmpty(
                                        range.group(2),
                                        range.group(4)
                                )
                        );

                if (minimum > maximum) {
                    return "REVIEW";
                }

                if (!compatibleUnits(
                        specificationUnit,
                        resultUnit)) {
                    return "REVIEW";
                }

                return actual >= minimum &&
                        actual <= maximum
                        ? "PASS" : "FAIL";
            }

            Matcher limit = LIMIT.matcher(specification);

            if (limit.find()) {

                String operator =
                        limit.group(1).toUpperCase();

                double limitValue =
                        Double.parseDouble(limit.group(2));

                String specificationUnit =
                        normalizeUnit(limit.group(3));

                if (!compatibleUnits(
                        specificationUnit,
                        resultUnit)) {
                    return "REVIEW";
                }

                if ("pH".equalsIgnoreCase(parameter) &&
                        limitValue > 14) {
                    return "REVIEW";
                }

                if (Arrays.asList(
                        "NMT", "NOT MORE THAN",
                        "MAXIMUM", "MAX", "MAX.",
                        "<=", "<"
                ).contains(operator)) {

                    return operator.equals("<")
                            ? (actual < limitValue ? "PASS" : "FAIL")
                            : (actual <= limitValue ? "PASS" : "FAIL");
                }

                if (Arrays.asList(
                        "NLT", "NOT LESS THAN",
                        "MINIMUM", "MIN", "MIN.",
                        ">=", ">"
                ).contains(operator)) {

                    return operator.equals(">")
                            ? (actual > limitValue ? "PASS" : "FAIL")
                            : (actual >= limitValue ? "PASS" : "FAIL");
                }
            }

        } catch (Exception e) {
            return "REVIEW";
        }

        return "REVIEW";
    }

    private boolean compatibleUnits(
            String specificationUnit,
            String resultUnit) {

        if (specificationUnit.isEmpty() ||
                resultUnit.isEmpty()) {
            return true;
        }

        return specificationUnit.equalsIgnoreCase(resultUnit);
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
