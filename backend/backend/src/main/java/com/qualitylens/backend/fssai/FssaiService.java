package com.qualitylens.backend.fssai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qualitylens.backend.service.PdfTextExtractionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

@Service
public class FssaiService {

    private static final Logger log = LoggerFactory.getLogger(FssaiService.class);
    private static final Pattern PHARMA = Pattern.compile(
            "(?i)pharmacop|drug\\s+(mfg|manufacturing)|\\bgrade\\s*:\\s*(IP|BP|USP|EP)\\b|\\b(BP|USP|Ph\\.\\s?Eur)\\b");
    private static final Map<String, String> KEYWORDS = Map.of(
            "Wheat Flour (Atta)", "\\batta\\b|whole wheat flour",
            "Maida", "\\bmaida\\b|refined wheat flour",
            "Semolina (Suji/Rawa)", "\\bsemolina\\b|\\bsuji\\b|\\brawa\\b",
            "Besan", "\\bbesan\\b|gram flour");

    private final FssaiRuleRepository ruleRepository;
    private final FssaiCheckRepository checkRepository;
    private final PdfTextExtractionService extractionService;
    private final List<FssaiRule> builtIn;

    public FssaiService(FssaiRuleRepository ruleRepository, FssaiCheckRepository checkRepository,
                        PdfTextExtractionService extractionService) {
        this.ruleRepository = ruleRepository;
        this.checkRepository = checkRepository;
        this.extractionService = extractionService;
        this.builtIn = loadBuiltInRules();
    }

    /** Never stops the application: without a complete, valid file every FSSAI check is REVIEW. */
    private static List<FssaiRule> loadBuiltInRules() {
        try (InputStream in = FssaiService.class.getResourceAsStream("/fssai-rules.json")) {
            if (in == null) {
                log.warn("[FSSAI] fssai-rules.json is not in src/main/resources; no built-in rules loaded");
                return List.of();
            }
            List<FssaiRule> rules = new ObjectMapper().readValue(in, new TypeReference<List<FssaiRule>>() {});
            // A partly loaded standard could pass a product, so one bad entry rejects the file.
            if (rules == null || !rules.stream().allMatch(FssaiService::usable)) {
                log.warn("[FSSAI] fssai-rules.json has an incomplete rule; no built-in rules loaded");
                return List.of();
            }
            log.info("[FSSAI] loaded {} built-in rules", rules.size());
            return rules;
        } catch (Exception e) {
            log.warn("[FSSAI] could not read fssai-rules.json; no built-in rules loaded", e);
            return List.of();
        }
    }

    private static boolean usable(FssaiRule r) {
        return r != null && !blank(r.category) && !blank(r.parameter) && !blank(r.unit)
                && !blank(r.lastVerified) && r.limit != null
                && ("MAX".equals(r.operator) || "MIN".equals(r.operator));
    }

    /** Built-in verified rules, replaced by newer versions saved in MongoDB. */
    private List<FssaiRule> allRules() {
        Map<String, FssaiRule> rules = new LinkedHashMap<>();
        builtIn.forEach(r -> rules.put(r.category + "|" + r.parameter, r));
        try {
            ruleRepository.findAll().stream()
                    .filter(FssaiService::usable)
                    .sorted(Comparator.comparing((FssaiRule r) -> r.lastVerified))
                    .forEach(r -> rules.put(r.category + "|" + r.parameter, r));
        } catch (Exception e) {
            log.warn("[FSSAI] database unavailable, using built-in rules");
        }
        return new ArrayList<>(rules.values());
    }

    public List<String> categories() {
        return allRules().stream().map(r -> r.category).distinct().toList();
    }

    public List<FssaiRule> rules(String category) {
        return allRules().stream().filter(r -> r.category.equalsIgnoreCase(category)).toList();
    }

    public FssaiRule save(FssaiRule r) {
        if (blank(r.category) || blank(r.parameter) || blank(r.clause) || blank(r.unit) || r.limit == null
                || blank(r.regulation) || blank(r.version) || blank(r.lastVerified)
                || r.sourceUrl == null || !r.sourceUrl.matches("https://(www\\.)?fssai\\.gov\\.in/.*")
                || !("MAX".equals(r.operator) || "MIN".equals(r.operator))) {
            throw new IllegalArgumentException("Rule needs every reference field and an fssai.gov.in source.");
        }
        r.id = null; // every change is a new version
        return ruleRepository.save(r);
    }

    public Map<String, Object> validate(MultipartFile file, String category) throws Exception {
        PdfTextExtractionService.ExtractionResult extraction = extractionService.extract(file);
        String text = extraction.getText();
        if (PHARMA.matcher(text).find()) {
            throw new IllegalArgumentException(
                    "This looks like a pharmaceutical certificate. Use the pharmaceutical analysis instead.");
        }
        List<String> detected = KEYWORDS.entrySet().stream()
                .filter(k -> Pattern.compile("(?i)" + k.getValue()).matcher(text).find())
                .map(Map.Entry::getKey).sorted().toList();
        String chosen = !blank(category) ? category : detected.size() == 1 ? detected.get(0) : "";
        if (text.matches("(?is).*(protein[ -]rich|durum).*")) chosen = ""; // separate standards, not loaded

        List<FssaiEvaluator.Row> rows = new ArrayList<>();
        for (PdfTextExtractionService.Page page : extraction.getPages()) {
            for (PdfTextExtractionService.Row r : page.getRows()) {
                rows.add(new FssaiEvaluator.Row(r.getName(), r.getSpecification(), r.getResult(), r.getConfidence()));
            }
        }
        Map<String, Object> result = FssaiEvaluator.evaluate(chosen.isEmpty() ? List.of() : rules(chosen), rows);
        if (chosen.isEmpty()) {
            result.put("overallStatus", FssaiEvaluator.REVIEW);
            result.put("message", "Product category unknown or unsupported. Select it, or review manually.");
        } else if (!blank(category) && !detected.isEmpty() && !detected.contains(category)) {
            result.put("overallStatus", FssaiEvaluator.REVIEW);
            result.put("message", "The selected category does not match the certificate (" + String.join(", ", detected) + ").");
        }
        result.put("category", chosen.isEmpty() ? "Unknown" : chosen);
        result.put("fileName", file.getOriginalFilename());

        FssaiCheck check = new FssaiCheck();
        check.fileName = file.getOriginalFilename();
        check.sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(file.getBytes()));
        check.createdAt = Instant.now().toString();
        check.result = result;
        result.put("sha256", check.sha256);
        try {
            result.put("checkId", checkRepository.save(check).id);
        } catch (Exception e) {
            log.warn("[FSSAI] result not saved, database unavailable");
        }
        return result;
    }

    public Optional<FssaiCheck> result(String id) {
        return checkRepository.findById(id);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}