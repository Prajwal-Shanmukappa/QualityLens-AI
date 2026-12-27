package com.qualitylens.backend.fssai;

import org.springframework.data.mongodb.repository.MongoRepository;

public interface FssaiCheckRepository extends MongoRepository<FssaiCheck, String> {
}