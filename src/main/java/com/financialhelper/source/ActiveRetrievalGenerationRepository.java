package com.financialhelper.source;


import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;
import java.util.UUID;

public interface ActiveRetrievalGenerationRepository
        extends JpaRepository<ActiveRetrievalGeneration, Boolean> {

    @Query(value = "SELECT retrieval_generation_id FROM active_retrieval_generation WHERE singleton_key=TRUE", nativeQuery = true)
    Optional<UUID> findCurrentGenerationId();

    @Query(
            """
            select active
            from ActiveRetrievalGeneration active
            join fetch active.retrievalGeneration
            where active.singletonKey = true
            """
    )
    Optional<ActiveRetrievalGeneration> findSingleton();
}
