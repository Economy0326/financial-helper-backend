package com.financialhelper.consultation;

import org.springframework.data.repository.Repository;

import java.util.Optional;
import java.util.UUID;

public interface ConsultationRepository
        extends Repository<Consultation, UUID> {

    Optional<Consultation> findById(UUID id);
}
