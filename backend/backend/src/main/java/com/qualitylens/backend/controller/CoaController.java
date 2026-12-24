package com.qualitylens.backend.controller;

import com.qualitylens.backend.service.CoaAnalysisService;
import com.qualitylens.backend.service.GeminiService;
import com.qualitylens.backend.service.PdfTextExtractionService;

import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/coa")
@CrossOrigin(origins = {
        "https://fabulous-axolotl-e3e5a7.netlify.app",
        "http://localhost:5173",
        "http://localhost:5174"
})
public class CoaController {

    private final CoaAnalysisService coaAnalysisService;
    private final GeminiService geminiService;
    private final PdfTextExtractionService pdfTextExtractionService;

    public CoaController(
            CoaAnalysisService coaAnalysisService,
            GeminiService geminiService,
            PdfTextExtractionService pdfTextExtractionService) {
        this.coaAnalysisService = coaAnalysisService;
        this.geminiService = geminiService;
        this.pdfTextExtractionService = pdfTextExtractionService;
    }

    @PostMapping("/analyze")
    public Map<String, Object> analyzeCoa(
            @RequestParam("file") MultipartFile file) {

        Map<String, Object> response = new HashMap<>();

        try {
            if (file == null || file.isEmpty()) {
                response.put("success", false);
                response.put("message", "Please upload a PDF file.");
                return response;
            }

            String contentType = file.getContentType();
            if (contentType == null
                    || !contentType.equalsIgnoreCase("application/pdf")) {
                response.put("success", false);
                response.put("message", "Only PDF files are allowed.");
                return response;
            }

            PdfTextExtractionService.ExtractionResult extraction =
                    pdfTextExtractionService.extract(file);
            String extractedText = extraction.getText();
            int pageCount = extraction.getPageCount();

            // Existing rule-based analysis
            Map<String, Object> qualityAnalysis =
                    coaAnalysisService.analyzeText(extractedText);

            // Gemini AI summary
            String aiSummary;
            try {
                aiSummary = geminiService.analyzeText(extractedText);

                if (aiSummary == null || aiSummary.trim().isEmpty()) {
                    aiSummary = "Gemini returned an empty summary.";
                }
            } catch (Exception aiException) {
                aiSummary = "Gemini summary failed: "
                        + aiException.getMessage();
            }

            // Include the summary at the top level and inside qualityAnalysis
            response.put("aiSummary", aiSummary);
            qualityAnalysis.put("aiSummary", aiSummary);

            String overallStatus = String.valueOf(
                    qualityAnalysis.getOrDefault("overallStatus", "REVIEW")
            );

            int totalParameters =
                    getIntegerValue(qualityAnalysis.get("totalParameters"));
            int passCount =
                    getIntegerValue(qualityAnalysis.get("passCount"));
            int failCount =
                    getIntegerValue(qualityAnalysis.get("failCount"));
            int reviewCount =
                    getIntegerValue(qualityAnalysis.get("reviewCount"));

            response.put("success", true);
            response.put("fileName", file.getOriginalFilename());
            response.put("fileSize", file.getSize());
            response.put("pageCount", pageCount);
            response.put("extractionMethod", extraction.getMethod());
            response.put(
                    "message",
                    "Certificate of Analysis successfully analyzed."
            );
            response.put("supplier", extractSupplier(extractedText));
            response.put("batchNumber", extractBatchNumber(extractedText));
            response.put("overallStatus", overallStatus);
            response.put("totalParameters", totalParameters);
            response.put("passCount", passCount);
            response.put("failCount", failCount);
            response.put("reviewCount", reviewCount);
            response.put("extractedText", extractedText);
            response.put("qualityAnalysis", qualityAnalysis);
            response.put("savedToDatabase", false);

            return response;

        } catch (IOException e) {
            response.put("success", false);
            response.put("message", "Error reading PDF: " + e.getMessage());
            return response;

        } catch (Exception e) {
            response.put("success", false);
            response.put("message", "Analysis error: " + e.getMessage());
            return response;
        }
    }

    private int getIntegerValue(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        return 0;
    }

    private String extractSupplier(String text) {
        for (String line : text.split("\\r?\\n")) {
            String lowerLine = line.toLowerCase();

            if (lowerLine.contains("manufacturer")
                    || lowerLine.contains("supplier")
                    || lowerLine.contains("company name")) {
                return line.trim();
            }
        }
        return "Not detected";
    }

    private String extractBatchNumber(String text) {
        for (String line : text.split("\\r?\\n")) {
            String lowerLine = line.toLowerCase();

            if (lowerLine.contains("batch no")
                    || lowerLine.contains("batch number")
                    || lowerLine.contains("lot no")
                    || lowerLine.contains("lot number")) {
                return line.trim();
            }
        }
        return "Not detected";
    }
}