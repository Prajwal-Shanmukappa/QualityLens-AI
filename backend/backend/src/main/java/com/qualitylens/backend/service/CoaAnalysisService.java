
package com.qualitylens.backend.service;

import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class CoaAnalysisService {

    private final GeminiService geminiService;

    public CoaAnalysisService(GeminiService geminiService) {
        this.geminiService = geminiService;
    }

    private static final List<String> PARAMETERS = Arrays.asList(
            "Assay",
            "pH",
            "Moisture",
            "Loss on Drying",
            "Heavy Metals",
            "Impurity",
            "Purity",
            "Appearance",
            "Density",
            "Residue on Ignition",
            "Sulphated Ash",
            "Chloride"
    );

    private static final Pattern RANGE = Pattern.compile(
            "(-?\\d+(?:\\.\\d+)?)\\s*(?:-|–|—|to)\\s*(-?\\d+(?:\\.\\d+)?)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern LIMIT = Pattern.compile(
            "(?i)(NMT|NLT|NOT MORE THAN|NOT LESS THAN|MAXIMUM|MINIMUM|MAX|MIN|<=|>=|<|>)\\s*[:=]?\\s*(-?\\d+(?:\\.\\d+)?)"
    );

    private static final Pattern NUMBER = Pattern.compile(
            "-?\\d+(?:\\.\\d+)?"
    );

    public Map<String, Object> analyzeText(String extractedText) {

        System.out.println("\n========== EXTRACTED COA TEXT ==========");
        System.out.println(extractedText);
        System.out.println("========== END EXTRACTED COA TEXT ==========\n");

        Map<String, Object> analysis = new LinkedHashMap<>();
        List<Map<String, Object>> results = new ArrayList<>();

        if (extractedText == null || extractedText.trim().isEmpty()) {
            analysis.put("overallStatus", "REVIEW");
            analysis.put("totalParameters", 0);
            analysis.put("passCount", 0);
            analysis.put("failCount", 0);
            analysis.put("reviewCount", 0);
            analysis.put("parameters", results);
            analysis.put("aiSummary", "No readable text was extracted.");
            return analysis;
        }

        String text = normalize(extractedText);
        String[] lines = text.split("\\r?\\n");

        for (String parameter : PARAMETERS) {
            Map<String, Object> result =
                    analyzeParameter(parameter, lines);

            if (result != null) {
                results.add(result);
            }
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

        String overallStatus = fail > 0 ? "FAIL"
                : review > 0 ? "REVIEW"
                : pass > 0 ? "PASS" : "REVIEW";

        analysis.put("overallStatus", overallStatus);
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
            e.printStackTrace();
            analysis.put(
                    "aiSummary",
                    "AI summary unavailable. Check Gemini API configuration."
            );
        }

        return analysis;
    }

    private String normalize(String text) {
        return text
                .replace('\u00A0', ' ')
                .replace("−", "-")
                .replace("–", "-")
                .replace("—", "-")
                .replace("≤", "<=")
                .replace("≥", ">=")
                .replaceAll("[\\t]+", " ")
                .replaceAll(" +", " ")
                .trim();
    }

    private Map<String, Object> analyzeParameter(
            String parameter,
            String[] lines) {

        String matchedLine = null;
        String remaining = null;

        Pattern parameterPattern = getParameterPattern(parameter);

        for (String line : lines) {
            String candidate = line.trim();

            if (candidate.isEmpty()) {
                continue;
            }

            Matcher matcher = parameterPattern.matcher(candidate);

            if (matcher.find()) {
                matchedLine = candidate;
                remaining = candidate.substring(matcher.end()).trim();
                break;
            }
        }

        if (matchedLine == null) {
            return null;
        }

        String specification = extractSpecification(remaining);
        String resultValue = extractResult(remaining, specification);

        if ("Appearance".equals(parameter)) {
            String[] descriptions = extractRepeatedDescription(remaining);

            if (descriptions != null) {
                specification = descriptions[0];
                resultValue = descriptions[1];
            }
        }

        String status = "REVIEW";
        String explanation =
                "Specification or result could not be reliably extracted.";

        if (specification != null && resultValue != null) {
            status = compareResult(resultValue, specification);
            explanation = generateExplanation(
                    parameter, resultValue, specification, status
            );
        }

        Map<String, Object> item = new LinkedHashMap<>();

        item.put("parameter", parameter);
        item.put("specification",
                specification == null ? "Not identified" : specification);
        item.put("result",
                resultValue == null ? "Not identified" : resultValue);
        item.put("status", status);
        item.put("explanation", explanation);
        item.put("sourceLine", matchedLine);

        System.out.println(
                "[COA] " + parameter
                + " | Specification: " + specification
                + " | Result: " + resultValue
                + " | Status: " + status
        );

        return item;
    }

    private Pattern getParameterPattern(String parameter) {

        String expression;

        switch (parameter) {
            case "pH":
                expression = "\\bp\\s*h\\b";
                break;

            case "Loss on Drying":
                expression = "\\b(?:loss on drying|LOD)\\b";
                break;

            case "Heavy Metals":
                expression = "\\bheavy metals?\\b";
                break;

            case "Impurity":
                expression = "\\bimpurities?\\b";
                break;

            case "Residue on Ignition":
                expression = "\\bresidue on ignition\\b";
                break;

            case "Sulphated Ash":
                expression = "\\bsulphated ash\\b";
                break;

            default:
                expression = "\\b" + Pattern.quote(parameter) + "\\b";
        }

        return Pattern.compile(expression, Pattern.CASE_INSENSITIVE);
    }

    private String extractSpecification(String text) {

        if (text == null || text.isEmpty()) {
            return null;
        }

        Matcher limitMatcher = LIMIT.matcher(text);

        if (limitMatcher.find()) {
            return limitMatcher.group().trim();
        }

        Matcher rangeMatcher = RANGE.matcher(text);

        if (rangeMatcher.find()) {
            return rangeMatcher.group().trim();
        }

        return null;
    }

    private String extractResult(
            String text,
            String specification) {

        if (text == null || specification == null) {
            return null;
        }

        int position = text.indexOf(specification);

        if (position < 0) {
            return null;
        }

        String afterSpecification =
                text.substring(position + specification.length()).trim();

        Matcher matcher = NUMBER.matcher(afterSpecification);

        if (matcher.find()) {
            return matcher.group();
        }

        return null;
    }

    private String[] extractRepeatedDescription(String text) {

        if (text == null || text.trim().isEmpty()) {
            return null;
        }

        Matcher matcher = Pattern.compile(
                "(?i)^(.+?)\\s+\\1$"
        ).matcher(text.trim());

        if (matcher.matches()) {
            String description = matcher.group(1).trim();
            return new String[]{description, description};
        }

        return null;
    }

    private String compareResult(
            String result,
            String specification) {

        try {
            double actual = Double.parseDouble(
                    result.replace("%", "").trim()
            );

            Matcher rangeMatcher = RANGE.matcher(specification);

            if (rangeMatcher.find()) {
                double minimum =
                        Double.parseDouble(rangeMatcher.group(1));
                double maximum =
                        Double.parseDouble(rangeMatcher.group(2));

                return actual >= minimum && actual <= maximum
                        ? "PASS" : "FAIL";
            }

            Matcher limitMatcher = LIMIT.matcher(specification);

            if (limitMatcher.find()) {
                String operator =
                        limitMatcher.group(1).toUpperCase();

                double limit =
                        Double.parseDouble(limitMatcher.group(2));

                if (operator.equals("NMT")
                        || operator.equals("NOT MORE THAN")
                        || operator.equals("MAXIMUM")
                        || operator.equals("MAX")
                        || operator.equals("<=")
                        || operator.equals("<")) {

                    return operator.equals("<")
                            ? (actual < limit ? "PASS" : "FAIL")
                            : (actual <= limit ? "PASS" : "FAIL");
                }

                if (operator.equals("NLT")
                        || operator.equals("NOT LESS THAN")
                        || operator.equals("MINIMUM")
                        || operator.equals("MIN")
                        || operator.equals(">=")
                        || operator.equals(">")) {

                    return operator.equals(">")
                            ? (actual > limit ? "PASS" : "FAIL")
                            : (actual >= limit ? "PASS" : "FAIL");
                }
            }

        } catch (Exception e) {
            return "REVIEW";
        }

        return "REVIEW";
    }

    private String generateExplanation(
            String parameter,
            String result,
            String specification,
            String status) {

        if ("PASS".equals(status)) {
            return parameter + " result " + result
                    + " meets specification " + specification + ".";
        }

        if ("FAIL".equals(status)) {
            return parameter + " result " + result
                    + " is outside specification " + specification + ".";
        }

        return "Human review is required for " + parameter + ".";
    }
}
