package com.qualitylens.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.Map;

@Service
public class GeminiService {

    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    @Value("${GEMINI_API_KEY:}")
    private String apiKey;

    public GeminiService(ObjectMapper objectMapper) {
        this.restClient = RestClient.create();
        this.objectMapper = objectMapper;
    }

    public String analyzeText(String extractedText) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("GEMINI_API_KEY is not configured.");
        }

        if (extractedText == null || extractedText.isBlank()) {
            return "No readable text was extracted from the uploaded PDF.";
        }

        String prompt = """
                You are an AI assistant for analyzing Certificates of Analysis (CoA).

                Analyze the following extracted CoA text. Explain:
                1. The product/material name and batch/lot details, if present.
                2. The listed test parameters, specifications, and reported results.
                3. Which results appear to pass, fail, or need human review.
                4. Any missing, unclear, or inconsistent information.

                Do not invent values or claim a result passed unless the text supports it.
                If the document does not provide enough information, say so.
                This is an informational review, not a certification or regulatory approval.

                Extracted CoA text:
                """ + extractedText;

        try {
            Map<String, Object> requestBody = Map.of(
                    "contents", new Object[]{
                            Map.of(
                                    "parts", new Object[]{
                                            Map.of("text", prompt)
                                    }
                                )
                    }
            );

            String response = restClient.post()
                    .uri("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent")
                    .header("x-goog-api-key", apiKey)
                    .header("Content-Type", "application/json")
                    .body(requestBody)
                    .retrieve()
                    .body(String.class);

            if (response == null || response.isBlank()) {
                return "AI analysis returned an empty response.";
            }

            JsonNode root = objectMapper.readTree(response);
            JsonNode textNode = root.path("candidates")
                    .path(0)
                    .path("content")
                    .path("parts")
                    .path(0)
                    .path("text");

            if (textNode.isMissingNode() || textNode.isNull()) {
                return "AI analysis could not be read from the response.";
            }

            return textNode.asText();

        } catch (Exception e) {
            throw new RuntimeException("Gemini analysis failed: " + e.getMessage(), e);
        }
    }
}