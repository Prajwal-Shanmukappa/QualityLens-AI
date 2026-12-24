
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

    private static final List<String> PARAMETERS = Arrays.asList(
            "Assay", "pH", "Moisture",
            "Appearance", "Sulphated Ash", "Chloride"
    );

    private static final Pattern RANGE = Pattern.compile(
            "(-?\\d+(?:\\.\\d+)?)\\s*(?:-|–|—|to)\\s*(-?\\d+(?:\\.\\d+)?)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern LIMIT = Pattern.compile(
            "(?i)(NMT|NLT|NOT MORE THAN|NOT LESS THAN|MAXIMUM|MINIMUM|MAX|MIN|<=|>=|<|>)\\s*[:=]?\\s*(-?\\d+(?:\\.\\d+)?)"
    );

    private static final Pattern NUMBER =
            Pattern.compile("-?\\d+(?:\\.\\d+)?");

    public Map<String, Object> analyzeText(String extractedText) {

        if (extractedText == null || extractedText.trim().isEmpty()) {
            return emptyAnalysis();
        }

        List<String> lines = Arrays.asList(
                extractedText.replace('\u00A0', ' ')
                        .replace("−", "-")
                        .split("\\r?\\n")
        );

        List<Map<String, Object>> results = new ArrayList<>();

        for (String parameter : PARAMETERS) {
            results.add(analyzeParameter(parameter, lines));
        }

        int pass = 0, fail = 0, review = 0;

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
            analysis.put("aiSummary", geminiService.analyzeText(extractedText));
        } catch (Exception e) {
            analysis.put("aiSummary",
                    "AI summary unavailable. Check Gemini API configuration.");
        }

        return analysis;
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

    private Map<String, Object> analyzeParameter(
            String parameter, List<String> lines) {

        String specification = null;
        String resultValue = null;
        String sourceLine = "";

        for (int i = 0; i < lines.size(); i++) {

            if (!matchesParameter(lines.get(i), parameter)) {
                continue;
            }

            // Only use this parameter's line and immediate continuation.
            StringBuilder segment = new StringBuilder(lines.get(i));

            for (int j = i + 1; j < Math.min(lines.size(), i + 3); j++) {

                if (containsAnotherParameter(lines.get(j), parameter)) {
                    break;
                }

                segment.append(" ").append(lines.get(j));
            }

            String candidate = segment.toString();

            if ("Appearance".equals(parameter)) {
                sourceLine = candidate;
                String appearance = findAppearance(candidate);

                if (appearance != null) {
                    specification = appearance;
                    resultValue = appearance;
                }
                break;
            }

            String spec = findSpecification(candidate);
            String value = spec == null
                    ? null : findResultAfterSpecification(candidate, spec);

            if (spec != null && value != null) {
                specification = spec;
                resultValue = value;
                sourceLine = candidate;
                break;
            }

            if (sourceLine.isEmpty()) {
                sourceLine = candidate;
                specification = spec;
            }
        }

        String status = "REVIEW";
        String explanation =
                "Could not reliably identify this parameter's own specification and result.";

        if ("Appearance".equals(parameter)) {
            explanation = resultValue == null
                    ? "Appearance information was not reliably identified."
                    : "Appearance text detected; independent specification and result verification is required.";
        } else if (specification != null && resultValue != null) {
            status = compare(resultValue, specification);

            explanation = "PASS".equals(status)
                    ? "Result " + resultValue + " meets specification " + specification + "."
                    : "FAIL".equals(status)
                    ? "Result " + resultValue + " is outside specification " + specification + "."
                    : "Result requires human verification.";
        }

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("parameter", parameter);
        item.put("specification",
                specification == null ? "Not identified" : specification);
        item.put("result",
                resultValue == null ? "Not identified" : resultValue);
        item.put("status", status);
        item.put("explanation", explanation);
        item.put("sourceLine", sourceLine.trim());

        System.out.println("[COA] " + parameter
                + " | Specification: " + specification
                + " | Result: " + resultValue
                + " | Status: " + status);

        return item;
    }

    private boolean containsAnotherParameter(String line, String current) {
        for (String parameter : PARAMETERS) {
            if (!parameter.equals(current) &&
                    matchesParameter(line, parameter)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesParameter(String line, String parameter) {

        String regex;

        switch (parameter) {
            case "pH":
                regex = "(?i)\\bp\\s*h\\b";
                break;
            case "Sulphated Ash":
                regex = "(?i)\\bsulphated\\s+ash\\b";
                break;
            default:
                regex = "(?i)\\b" + Pattern.quote(parameter) + "\\b";
        }

        return Pattern.compile(regex).matcher(line).find();
    }

    private String findSpecification(String text) {

        Matcher limit = LIMIT.matcher(text);
        if (limit.find()) return limit.group().trim();

        Matcher range = RANGE.matcher(text);
        if (range.find()) return range.group().trim();

        return null;
    }

    private String findResultAfterSpecification(
            String text, String specification) {

        int index = text.indexOf(specification);
        if (index < 0) return null;

        String after = text.substring(index + specification.length());
        Matcher number = NUMBER.matcher(after);

        return number.find() ? number.group() : null;
    }

    private String findAppearance(String text) {
        Matcher matcher = Pattern.compile(
                "(?i)white\\s+crystalline\\s+powder"
        ).matcher(text);

        return matcher.find() ? matcher.group().trim() : null;
    }

    private String compare(String result, String specification) {

        try {
            double actual = Double.parseDouble(result);

            Matcher range = RANGE.matcher(specification);

            if (range.find()) {
                double min = Double.parseDouble(range.group(1));
                double max = Double.parseDouble(range.group(2));
                return actual >= min && actual <= max ? "PASS" : "FAIL";
            }

            Matcher limit = LIMIT.matcher(specification);

            if (limit.find()) {
                String operator = limit.group(1).toUpperCase();
                double value = Double.parseDouble(limit.group(2));

                if (Arrays.asList("NMT", "NOT MORE THAN", "MAXIMUM",
                        "MAX", "<=", "<").contains(operator)) {
                    return operator.equals("<")
                            ? (actual < value ? "PASS" : "FAIL")
                            : (actual <= value ? "PASS" : "FAIL");
                }

                if (Arrays.asList("NLT", "NOT LESS THAN", "MINIMUM",
                        "MIN", ">=", ">").contains(operator)) {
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
}
