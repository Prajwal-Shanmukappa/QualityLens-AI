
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
                Arrays.asList("Moisture", "Loss on drying",
                        "Loss on Drying", "LOD"));

        ALIASES.put("Appearance",
                Arrays.asList("Appearance", "Description"));

        ALIASES.put("Sulphated Ash",
                Arrays.asList("Sulphated ash", "Sulphated Ash"));

        ALIASES.put("Chloride",
                Arrays.asList("Chloride"));

        ALIASES.put("Impurity K",
                Arrays.asList("Impurity K"));

        ALIASES.put("Bulk Density",
                Arrays.asList("Bulk Density"));
    }

    private static final Pattern SPECIFICATION = Pattern.compile(
            "(?i)(NMT|NLT|NOT MORE THAN|NOT LESS THAN|MAXIMUM|MINIMUM|MAX\\.?|MIN\\.?|<=|>=|<|>)\\s*[:=]?\\s*\\d+(?:\\.\\d+)?\\s*(?:%|ppm|ppb|w/w|g/ml|mg/ml|°C)?"
            + "|\\d+(?:\\.\\d+)?\\s*(?:-|–|—|to)\\s*\\d+(?:\\.\\d+)?\\s*(?:%|ppm|ppb|w/w|g/ml|mg/ml|°C)?",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern NUMBER_WITH_UNIT =
            Pattern.compile(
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

        Map<String, Map<String, Object>> detected =
                new LinkedHashMap<>();

        for (String parameter : ALIASES.keySet()) {

            Map<String, Object> item =
                    analyzeParameter(parameter, lines);

            detected.put(parameter, item);
        }

        List<Map<String, Object>> results =
                new ArrayList<>(detected.values());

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
            String parameter, List<String> lines) {

        String specification = null;
        String resultValue = null;
        String sourceLine = "";
        String status = "REVIEW";
        String explanation = "Parameter not reliably detected.";

        for (String line : lines) {

            String alias = findAlias(line, parameter);

            if (alias == null) {
                continue;
            }

            // Parse only the current row. Never borrow values
            // from another parameter's row.
            String row = line.trim();

            if ("Appearance".equals(parameter)) {

                String[] descriptions =
                        extractAppearance(row, alias);

                if (descriptions != null) {
                    specification = descriptions[0];
                    resultValue = descriptions[1];
                    status = "REVIEW";
                    explanation =
                            "Appearance text detected. Human verification is required.";
                    sourceLine = row;
                    break;
                }

                continue;
            }

            String remaining = removeAlias(row, alias);

            Matcher specMatcher =
                    SPECIFICATION.matcher(remaining);

            if (!specMatcher.find()) {
                continue;
            }

            specification = specMatcher.group().trim();

            String afterSpecification =
                    remaining.substring(specMatcher.end()).trim();

            Matcher resultMatcher =
                    NUMBER_WITH_UNIT.matcher(afterSpecification);

            if (!resultMatcher.find()) {
                sourceLine = row;
                explanation =
                        "Specification detected, but result was not found in the same row.";
                continue;
            }

            String number = resultMatcher.group(1);
            String unit = resultMatcher.group(2);

            resultValue = number
                    + (unit == null ? "" : " " + unit);

            sourceLine = row;

            status = compare(resultValue, specification);

            explanation = "PASS".equals(status)
                    ? "Result meets the extracted specification."
                    : "FAIL".equals(status)
                    ? "Result is outside the extracted specification."
                    : "Unit or value requires human verification.";

            break;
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

        System.out.println(
                "[COA] " + parameter
                        + " | Specification: " + specification
                        + " | Result: " + resultValue
                        + " | Status: " + status
        );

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

    private String[] extractAppearance(
            String row, String alias) {

        String remaining = removeAlias(row, alias);

        Matcher matcher = Pattern.compile(
                "(?i)(white\\s+or\\s+almost\\s+white\\s+crystalline\\s+powder)"
                        + "\\s+(white\\s+crystalline\\s+powder)"
        ).matcher(remaining);

        if (matcher.find()) {
            return new String[] {
                    matcher.group(1),
                    matcher.group(2)
            };
        }

        return null;
    }

    private String compare(
            String result, String specification) {

        try {

            Matcher resultMatcher =
                    NUMBER_WITH_UNIT.matcher(result);

            if (!resultMatcher.find()) return "REVIEW";

            double actual =
                    Double.parseDouble(resultMatcher.group(1));

            String resultUnit = resultMatcher.group(2);

            Matcher range = Pattern.compile(
                    "(?i)(\\d+(?:\\.\\d+)?)\\s*(?:-|–|—|to)\\s*(\\d+(?:\\.\\d+)?)\\s*(%|ppm|ppb|w/w|g/ml|mg/ml|°C)?"
            ).matcher(specification);

            if (range.find()) {

                String specUnit = range.group(3);

                if (!compatibleUnits(specUnit, resultUnit)) {
                    return "REVIEW";
                }

                double min = Double.parseDouble(range.group(1));
                double max = Double.parseDouble(range.group(2));

                if ("pH".equalsIgnoreCase("")) {
                    return "REVIEW";
                }

                return actual >= min && actual <= max
                        ? "PASS" : "FAIL";
            }

            Matcher limit = Pattern.compile(
                    "(?i)(NMT|NLT|NOT MORE THAN|NOT LESS THAN|MAXIMUM|MINIMUM|MAX\\.?|MIN\\.?|<=|>=|<|>)\\s*(\\d+(?:\\.\\d+)?)\\s*(%|ppm|ppb|w/w|g/ml|mg/ml|°C)?"
            ).matcher(specification);

            if (limit.find()) {

                String operator = limit.group(1).toUpperCase();
                double limitValue =
                        Double.parseDouble(limit.group(2));

                String specUnit = limit.group(3);

                if (!compatibleUnits(specUnit, resultUnit)) {
                    return "REVIEW";
                }

                if (operator.equals("NMT")
                        || operator.equals("NOT MORE THAN")
                        || operator.startsWith("MAX")
                        || operator.equals("<=")
                        || operator.equals("<")) {

                    return operator.equals("<")
                            ? (actual < limitValue ? "PASS" : "FAIL")
                            : (actual <= limitValue ? "PASS" : "FAIL");
                }

                return operator.equals(">")
                        ? (actual > limitValue ? "PASS" : "FAIL")
                        : (actual >= limitValue ? "PASS" : "FAIL");
            }

        } catch (Exception e) {
            return "REVIEW";
        }

        return "REVIEW";
    }

    private boolean compatibleUnits(
            String specificationUnit, String resultUnit) {

        if (specificationUnit == null || resultUnit == null) {
            return true;
        }

        return specificationUnit.trim().equalsIgnoreCase(
                resultUnit.trim()
        );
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
