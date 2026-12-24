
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

    private static final List<String> REQUIRED_PARAMETERS =
            Arrays.asList(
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

    public Map<String, Object> analyzeText(String extractedText) {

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

        System.out.println(
                "\n========== COA STRUCTURED ANALYSIS =========="
        );

        // Read the position-based structured table.
        Map<String, String[]> tableRows =
                extractStructuredRows(extractedText);

        for (String parameter : REQUIRED_PARAMETERS) {

            String[] columns = findParameterRow(
                    parameter,
                    tableRows
            );

            Map<String, Object> item;

            if (columns == null) {
                item = createMissingParameter(parameter);
            } else {
                item = analyzeRow(parameter, columns);
            }

            results.add(item);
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

        String overallStatus;

        if (fail > 0) {
            overallStatus = "FAIL";
        } else if (review > 0) {
            overallStatus = "REVIEW";
        } else if (pass == REQUIRED_PARAMETERS.size()) {
            overallStatus = "PASS";
        } else {
            overallStatus = "REVIEW";
        }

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

    private Map<String, String[]> extractStructuredRows(
            String extractedText) {

        Map<String, String[]> rows = new LinkedHashMap<>();

        boolean insideTable = false;

        String[] lines = extractedText.split("\\r?\\n");

        for (String line : lines) {

            String candidate = line.trim();

            if (candidate.equalsIgnoreCase(
                    "STRUCTURED TABLE DATA:")) {
                insideTable = true;
                continue;
            }

            if (!insideTable || !candidate.contains("|")) {
                continue;
            }

            String[] columns = candidate.split("\\|", -1);

            if (columns.length != 4) {
                continue;
            }

            String test = clean(columns[0]);
            String specification = clean(columns[1]);
            String result = clean(columns[2]);
            String unit = clean(columns[3]);

            if (test.equalsIgnoreCase("Test")
                    || test.isEmpty()) {
                continue;
            }

            String key = normalizeParameter(test);

            if (key != null) {
                rows.put(
                        key,
                        new String[]{
                                specification,
                                result,
                                unit
                        }
                );

                System.out.println(
                        "[TABLE] " + test
                        + " | " + specification
                        + " | " + result
                        + " | " + unit
                );
            }
        }

        return rows;
    }

    private String normalizeParameter(String value) {

        String text = value.toLowerCase()
                .replaceAll("[^a-z0-9 ]", " ")
                .replaceAll("\\s+", " ")
                .trim();

        if (text.equals("assay")) {
            return "Assay";
        }

        if (text.startsWith("ph")) {
            return "pH";
        }

        if (text.equals("moisture")) {
            return "Moisture";
        }

        if (text.equals("appearance")) {
            return "Appearance";
        }

        if (text.equals("sulphated ash")
                || text.equals("sulfated ash")) {
            return "Sulphated Ash";
        }

        if (text.equals("chloride")) {
            return "Chloride";
        }

        return null;
    }

    private String[] findParameterRow(
            String parameter,
            Map<String, String[]> rows) {

        return rows.get(parameter);
    }

    private Map<String, Object> analyzeRow(
            String parameter,
            String[] columns) {

        String specification = clean(columns[0]);
        String result = clean(columns[1]);
        String unit = clean(columns[2]);

        String status = "REVIEW";
        String explanation;

        if (specification.isEmpty() || result.isEmpty()) {

            explanation =
                    "Specification or result is missing. Human verification is required.";

        } else if ("Appearance".equals(parameter)) {

            String expected = cleanDescription(specification);
            String actual = cleanDescription(result);

            status = expected.equalsIgnoreCase(actual)
                    ? "PASS" : "REVIEW";

            explanation = "PASS".equals(status)
                    ? "Appearance matches the stated specification."
                    : "Appearance needs human verification.";

        } else {

            status = compareResult(result, specification);

            explanation = generateExplanation(
                    parameter,
                    result,
                    specification,
                    status
            );
        }

        Map<String, Object> item = new LinkedHashMap<>();

        item.put("parameter", parameter);
        item.put("specification",
                specification.isEmpty()
                        ? "Not identified" : specification);
        item.put("result",
                result.isEmpty()
                        ? "Not identified" : result);
        item.put("unit", unit);
        item.put("status", status);
        item.put("explanation", explanation);

        System.out.println(
                "[COA] " + parameter
                + " | Specification: " + specification
                + " | Result: " + result
                + " | Unit: " + unit
                + " | Status: " + status
        );

        return item;
    }

    private Map<String, Object> createMissingParameter(
            String parameter) {

        Map<String, Object> item = new LinkedHashMap<>();

        item.put("parameter", parameter);
        item.put("specification", "Not identified");
        item.put("result", "Not identified");
        item.put("unit", "");
        item.put("status", "REVIEW");
        item.put(
                "explanation",
                "Parameter was not detected in the structured table. Human verification is required."
        );

        System.out.println(
                "[COA] " + parameter + " | Missing | REVIEW"
        );

        return item;
    }

    private String clean(String value) {

        if (value == null) {
            return "";
        }

        return value.trim()
                .replaceAll("\\s+", " ")
                .replaceAll("\\s*[-–—]\\s*$", "")
                .trim();
    }

    private String cleanDescription(String value) {

        return value.toLowerCase()
                .replaceAll("[^a-z0-9 ]", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private String compareResult(
            String result,
            String specification) {

        try {

            double actual = extractNumber(result);

            Matcher rangeMatcher = RANGE.matcher(specification);

            if (rangeMatcher.find()) {

                double minimum = Double.parseDouble(
                        rangeMatcher.group(1));

                double maximum = Double.parseDouble(
                        rangeMatcher.group(2));

                return actual >= minimum && actual <= maximum
                        ? "PASS" : "FAIL";
            }

            Matcher limitMatcher = LIMIT.matcher(specification);

            if (limitMatcher.find()) {

                String operator =
                        limitMatcher.group(1).toUpperCase();

                double limit = Double.parseDouble(
                        limitMatcher.group(2));

                switch (operator) {

                    case "NMT":
                    case "NOT MORE THAN":
                    case "MAXIMUM":
                    case "MAX":
                    case "<=":
                        return actual <= limit ? "PASS" : "FAIL";

                    case "<":
                        return actual < limit ? "PASS" : "FAIL";

                    case "NLT":
                    case "NOT LESS THAN":
                    case "MINIMUM":
                    case "MIN":
                    case ">=":
                        return actual >= limit ? "PASS" : "FAIL";

                    case ">":
                        return actual > limit ? "PASS" : "FAIL";

                    default:
                        return "REVIEW";
                }
            }

        } catch (Exception e) {
            return "REVIEW";
        }

        return "REVIEW";
    }

    private double extractNumber(String value) {

        Matcher matcher = Pattern.compile(
                "-?\\d+(?:\\.\\d+)?"
        ).matcher(value);

        if (matcher.find()) {
            return Double.parseDouble(matcher.group());
        }

        throw new IllegalArgumentException(
                "No numeric result found."
        );
    }

    private String generateExplanation(
            String parameter,
            String result,
            String specification,
            String status) {

        if ("PASS".equals(status)) {
            return parameter + " result " + result
                    + " meets specification "
                    + specification + ".";
        }

        if ("FAIL".equals(status)) {
            return parameter + " result " + result
                    + " is outside specification "
                    + specification + ".";
        }

        return "Human review is required for "
                + parameter + ".";
    }
}
