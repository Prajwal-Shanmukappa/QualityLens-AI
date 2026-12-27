package com.qualitylens.backend.fssai;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.List;

/** One regulatory limit with its source. Public fields keep JSON and MongoDB mapping simple. */
@Document("fssai_rules")
public class FssaiRule {
    @Id public String id;
    public String category, clause, parameter, operator, unit, regulation, version, sourceUrl, lastVerified, effectiveDate;
    public List<String> aliases;
    public Double limit;
    public boolean dryBasis;
}