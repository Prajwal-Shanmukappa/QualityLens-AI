package com.qualitylens.backend.fssai;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.Map;

/** Saved compliance result. The PDF itself is not stored, only its SHA-256. */
@Document("fssai_checks")
public class FssaiCheck {
    @Id public String id;
    public String fileName, sha256, createdAt;
    public Map<String, Object> result;
}