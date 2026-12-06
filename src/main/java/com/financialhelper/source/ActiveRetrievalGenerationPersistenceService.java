package com.financialhelper.source;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/** Read access to the historical retrieval generation pointer. */
@Service
public class ActiveRetrievalGenerationPersistenceService {
    private final ActiveRetrievalGenerationRepository activeRepository;

    public ActiveRetrievalGenerationPersistenceService(ActiveRetrievalGenerationRepository activeRepository) {
        this.activeRepository = activeRepository;
    }

    @Transactional(readOnly = true)
    public Optional<RetrievalGeneration> current() {
        return activeRepository.findSingleton()
                .map(ActiveRetrievalGeneration::getRetrievalGeneration);
    }

    /** Scalar query avoids returning a stale pointer from the JPA persistence context. */
    @Transactional(readOnly = true)
    public Optional<UUID> currentId() {
        return activeRepository.findCurrentGenerationId();
    }
}
