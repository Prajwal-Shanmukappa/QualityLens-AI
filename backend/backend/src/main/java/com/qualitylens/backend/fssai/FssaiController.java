package com.qualitylens.backend.fssai;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

@RestController
@RequestMapping("/api/fssai")
@CrossOrigin(origins = {
        "https://fabulous-axolotl-e3e5a7.netlify.app",
        "http://localhost:5173",
        "http://localhost:5174"
})
public class FssaiController {

    private final FssaiService service;
    private final String adminKey;

    public FssaiController(FssaiService service, @Value("${fssai.admin-key:}") String adminKey) {
        this.service = service;
        this.adminKey = adminKey;
    }

    @GetMapping("/categories")
    public Object categories() {
        return service.categories();
    }

    @GetMapping("/rules")
    public Object rules(@RequestParam String category) {
        return service.rules(category);
    }

    @PostMapping("/validate")
    public ResponseEntity<?> validate(@RequestParam("file") MultipartFile file,
                                      @RequestParam(value = "category", required = false) String category) {
        if (file.isEmpty() || !"application/pdf".equalsIgnoreCase(file.getContentType())
                || file.getSize() > 10 * 1024 * 1024) {
            return error(400, "Upload a PDF up to 10 MB.");
        }
        try {
            return ResponseEntity.ok(service.validate(file, category));
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        } catch (Exception e) {
            return error(500, "The certificate could not be analysed.");
        }
    }

    @GetMapping("/results/{id}")
    public ResponseEntity<?> result(@PathVariable String id) {
        try {
            return service.result(id).<ResponseEntity<?>>map(ResponseEntity::ok)
                    .orElseGet(() -> error(404, "Result not found."));
        } catch (Exception e) {
            return error(503, "Database is unavailable.");
        }
    }

    /** Disabled unless FSSAI_ADMIN_KEY is set on the server. */
    @PostMapping("/rules")
    public ResponseEntity<?> addRule(@RequestHeader(value = "X-Admin-Key", defaultValue = "") String key,
                                     @RequestBody FssaiRule rule) {
        if (adminKey.isBlank() || !MessageDigest.isEqual(adminKey.getBytes(StandardCharsets.UTF_8),
                key.getBytes(StandardCharsets.UTF_8))) {
            return error(403, "Not allowed.");
        }
        try {
            return ResponseEntity.ok(service.save(rule));
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        } catch (Exception e) {
            return error(503, "Database is unavailable.");
        }
    }

    private ResponseEntity<?> error(int status, String message) {
        return ResponseEntity.status(status).body(Map.of("message", message));
    }
}