package com.qualitylens.backend.controller;

import com.qualitylens.backend.service.CoaAnalysisService;
import com.qualitylens.backend.service.GeminiService;
import com.qualitylens.backend.service.PdfTextExtractionService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.*;

@RestController
@RequestMapping("/api/coa")
@CrossOrigin(origins = {
        "https://fabulous-axolotl-e3e5a7.netlify.app",
        "http://localhost:5173",
        "http://localhost:5174"
})
public class CoaController {

    private static final Logger log = LoggerFactory.getLogger(CoaController.class);

    private final CoaAnalysisService coaAnalysisService;
    private final GeminiService geminiService;
    private final PdfTextExtractionService extractionService;

    public CoaController(CoaAnalysisService coaAnalysisService,
                         GeminiService geminiService,
                         PdfTextExtractionService extractionService) {
        this.coaAnalysisService = coaAnalysisService;
        this.geminiService = geminiService;
        this.extractionService = extractionService;
    }

    @PostMapping("/analyze")
    public Map<String, Object> analyzeCoa(@RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            return error("Please upload a PDF file.");
        }
        if (!"application/pdf".equalsIgnoreCase(file.getContentType())) {
            return error("Only PDF files are allowed.");
        }

        try {
            long started = System.currentTimeMillis();
            PdfTextExtractionService.ExtractionResult extraction = extractionService.extract(file);
            if (extraction.getText().isBlank()) {
                return error("No readable text found in PDF.");
            }
            long extracted = System.currentTimeMillis();
            Map<String, Object> analysis = coaAnalysisService.analyze(extraction);
            long analysed = System.currentTimeMillis();

            String aiSummary;
            try {
                aiSummary = geminiService.summarize(extraction.getText(), analysis);
            } catch (Exception e) {
                aiSummary = "AI summary is unavailable. The rule-based results are unaffected.";
            }
            log.info("[COA] timing extractMs={} rulesMs={} aiMs={}",
                    extracted - started, analysed - extracted, System.currentTimeMillis() - analysed);
            analysis.put("aiSummary", aiSummary);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("success", true);
            response.put("fileName", file.getOriginalFilename());
            response.put("fileSize", file.getSize());
            response.put("pageCount", extraction.getPageCount());
            response.put("message", "Certificate of Analysis successfully analyzed.");
            response.put("supplier", extraction.getSupplier());
            response.put("supplierSource", extraction.getSupplierSource());
            response.put("batchNumber", collect(analysis, "batchNumber"));
            response.put("batchSize", collect(analysis, "batchSize"));
            response.put("extractionMethod", extraction.getMethod());
            for (String key : List.of("overallStatus", "totalParameters", "passCount", "failCount", "reviewCount")) {
                response.put(key, analysis.get(key));
            }
            response.put("aiSummary", aiSummary);
            response.put("extractedText", extraction.getText());
            response.put("qualityAnalysis", analysis);
            response.put("savedToDatabase", false);
            return response;

        } catch (Exception e) {
            log.error("[COA] analysis failed", e);
            return error("Analysis error: " + e.getMessage());
        }
    }

    /** Distinct values across all certificates, e.g. "24117101, 23107505". */
    @SuppressWarnings("unchecked")
    private String collect(Map<String, Object> analysis, String key) {
        Set<String> values = new LinkedHashSet<>();
        for (Map<String, Object> c : (List<Map<String, Object>>) analysis.get("certificates")) {
            if (c.get(key) != null) values.add(c.get(key).toString());
        }
        return values.isEmpty() ? "Not detected" : String.join(", ", values);
    }

    private Map<String, Object> error(String message) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("success", false);
        response.put("message", message);
        return response;
    }
}