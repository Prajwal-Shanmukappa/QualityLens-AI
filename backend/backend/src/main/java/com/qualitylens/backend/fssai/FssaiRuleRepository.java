package com.qualitylens.backend.fssai;

import org.springframework.data.mongodb.repository.MongoRepository;

public interface FssaiRuleRepository extends MongoRepository<FssaiRule, String> {
}