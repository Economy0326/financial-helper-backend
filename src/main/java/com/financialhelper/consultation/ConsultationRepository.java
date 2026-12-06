package com.financialhelper.consultation;


import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.repository.Repository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

public interface ConsultationRepository
        extends Repository<Consultation, UUID> {

    Optional<Consultation> findById(UUID id);

    Optional<Consultation> findFirstByAccount_IdAndStatusInOrderByUpdatedAtDesc(
            UUID accountId, Collection<ConsultationStatus> statuses);

    @Query("""
            select consultation from Consultation consultation
            where consultation.account.id = :accountId
              and (exists (select report.id from ConsultationReport report where report.consultation.id = consultation.id)
                or exists (select information.id from InformationReport information where information.consultation.id = consultation.id))
            order by consultation.updatedAt desc, consultation.id desc
            """)
    Page<Consultation> findHistoryByAccountId(
            @Param("accountId") UUID accountId, Pageable pageable);
}
