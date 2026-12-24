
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
            "Assay",
            "pH",
            "Moisture",
            "Appearance",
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

        Map<String, Object> analysis = new LinkedHashMap<>();
        List<Map<String, Object>> results = new ArrayList<>();

        if (extractedText == null || extractedText.trim().isEmpty()) {
            return emptyAnalysis();
        }

        System.out.println("========== COA ANALYSIS INPUT ==========");
        System.out.println(extractedText);
        System.out.println("========== END COA ANALYSIS INPUT ==========");

        List<String> lines = Arrays.asList(
                extractedText.replace('\u00A0', ' ')
                        .replace("−", "-")
                        .split("\\r?\\n")
        );

        for (String parameter : PARAMETERS) {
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

        String overall = fail > 0 ? "FAIL"
                : review > 0 ? "REVIEW"
                : "PASS";

        analysis.put("overallStatus", overall);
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

        List<String> windows = new ArrayList<>();

        for (int i = 0; i < lines.size(); i++) {
            if (matchesParameter(lines.get(i), parameter)) {

                int start = Math.max(0, i - 4);
                int end = Math.min(lines.size(), i + 5);

                StringBuilder window = new StringBuilder();

                for (int j = start; j < end; j++) {
                    window.append(lines.get(j)).append(" ");
                }

                windows.add(window.toString());
            }
        }

        String bestWindow = null;
        String specification = null;
        String resultValue = null;

        for (String window : windows) {

            String spec = findSpecification(window);
            String value = spec == null
                    ? null : findResultAfterSpecification(window, spec);

            if (spec != null && value != null) {
                bestWindow = window;
                specification = spec;
                resultValue = value;
                break;
            }

            if (bestWindow == null && spec != null) {
                bestWindow = window;
                specification = spec;
            } else if (bestWindow == null) {
                bestWindow = window;
            }
        }

        String status = "REVIEW";
        String explanation =
                "The parameter could not be reliably extracted. Human verification is required.";

        if ("Appearance".equals(parameter)) {

            String description = findAppearance(bestWindow);

            if (description != null) {
                specification = description;
                resultValue = description;
                status = "REVIEW";
                explanation =
                        "Appearance text was detected, but the specification and observed result could not be independently separated.";
            }

        } else if (specification != null && resultValue != null) {

            status = compare(resultValue, specification);

            explanation = "PASS".equals(status)
                    ? parameter + " result " + resultValue
                    + " meets specification " + specification + "."
                    : "FAIL".equals(status)
                    ? parameter + " result " + resultValue
                    + " is outside specification " + specification + "."
                    : "Human verification is required for " + parameter + ".";
        }

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("parameter", parameter);
        item.put("specification",
                specification == null ? "Not identified" : specification);
        item.put("result",
                resultValue == null ? "Not identified" : resultValue);
        item.put("status", status);
        item.put("explanation", explanation);
        item.put("sourceLine",
                bestWindow == null ? "" : bestWindow.trim());

        System.out.println(
                "[COA] " + parameter
                        + " | Specification: " + specification
                        + " | Result: " + resultValue
                        + " | Status: " + status
        );

        return item;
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

        if (limit.find()) {
            return limit.group().trim();
        }

        Matcher range = RANGE.matcher(text);

        if (range.find()) {
            return range.group().trim();
        }

        return null;
    }

    private String findResultAfterSpecification(
            String text, String specification) {

        int index = text.indexOf(specification);

        if (index < 0) return null;

        String after = text.substring(index + specification.length());

        Matcher number = NUMBER.matcher(after);

        if (number.find()) {
            return number.group();
        }

        return null;
    }

    private String findAppearance(String text) {

        if (text == null) return null;

        Matcher matcher = Pattern.compile(
                "(?i)white\\s+crystalline\\s+powder"
        ).matcher(text);

        if (matcher.find()) {
            return matcher.group().trim();
        }

        return null;
    }

    private String compare(String result, String specification) {

        try {
            double actual = Double.parseDouble(result);

            Matcher range = RANGE.matcher(specification);

            if (range.find()) {
                double min = Double.parseDouble(range.group(1));
                double max = Double.parseDouble(range.group(2));

                return actual >= min && actual <= max
                        ? "PASS" : "FAIL";
            }

            Matcher limit = LIMIT.matcher(specification);

            if (limit.find()) {
                String operator = limit.group(1).toUpperCase();
                double value = Double.parseDouble(limit.group(2));

                if (operator.equals("NMT")
                        || operator.equals("NOT MORE THAN")
                        || operator.equals("MAXIMUM")
                        || operator.equals("MAX")
                        || operator.equals("<=")
                        || operator.equals("<")) {

                    return operator.equals("<")
                            ? (actual < value ? "PASS" : "FAIL")
                            : (actual <= value ? "PASS" : "FAIL");
                }

                if (operator.equals("NLT")
                        || operator.equals("NOT LESS THAN")
                        || operator.equals("MINIMUM")
                        || operator.equals("MIN")
                        || operator.equals(">=")
                        || operator.equals(">")) {

                    return operator.equals(">")
                            ? (actual > value ? "PASS" : "FAIL")
                            : (actual >= value ? "PASS" : "FAIL");
                }
            }

        } catch (Exception ignored) {
            return "REVIEW";
        }

        return "REVIEW";
    }
}
