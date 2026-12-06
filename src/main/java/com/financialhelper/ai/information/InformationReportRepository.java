package com.financialhelper.ai.information;

import org.springframework.data.repository.Repository;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface InformationReportRepository extends Repository<InformationReport, UUID> {
    List<InformationReport> findByConsultation_IdInOrderByGeneratedAtDescIdDesc(Collection<UUID> consultationIds);
}
