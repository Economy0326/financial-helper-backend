package com.financialhelper.consultation;

import com.financialhelper.account.Account;
import com.financialhelper.guest.GuestSession;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "consultation")
public class Consultation {

    // =========================
    // Fields
    // =========================

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    // GuestSession 1 : Consultation N
    // LAZY: Consultation 조회 시 GuestSession을 즉시 조회하지 않음
    @ManyToOne(
            fetch = FetchType.LAZY,
            optional = false
    )
    @JoinColumn(
            name = "guest_session_id",
            nullable = false
    )
    private GuestSession guestSession;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "account_id")
    private Account account;

    @Enumerated(EnumType.STRING)
    @Column(
            name = "category",
            length = 32
    )
    private ConsultationCategory category;

    @Enumerated(EnumType.STRING)
    @Column(name = "scenario", length = 100)
    private ConsultationScenario scenario;

    @Column(name = "situation_text")
    private String situationText;

    @Column(name = "information_intake", nullable = false)
    private boolean informationIntake;

    @Enumerated(EnumType.STRING)
    @Column(name = "information_topic_hint", length = 64)
    private FinancialTopic informationTopicHint;

    @Enumerated(EnumType.STRING)
    @Column(name = "confirmed_information_topic", length = 64)
    private FinancialTopic confirmedInformationTopic;

    @Enumerated(EnumType.STRING)
    @Column(
            name = "status",
            nullable = false,
            length = 32
    )
    private ConsultationStatus status;

    @Enumerated(EnumType.STRING)
    @Column(
            name = "current_step",
            nullable = false,
            length = 32
    )
    private ConsultationStep currentStep;

    @Column(
            name = "case_input_revision",
            nullable = false
    )
    private long caseInputRevision;

    @Column(
            name = "follow_up_answer_revision",
            nullable = false
    )
    private long followUpAnswerRevision;

    @Column(
            name = "created_at",
            nullable = false
    )
    private OffsetDateTime createdAt;

    @Column(
            name = "updated_at",
            nullable = false
    )
    private OffsetDateTime updatedAt;

    // NEEDS_MORE_INFO 이후 사용자가 실제로 추가 정보 입력 FLOW를 연 횟수
    // Analysis Retry 횟수와 별개
    @Column(
            name = "information_supplement_count",
            nullable = false
    )
    private int informationSupplementCount;


    // =========================
    // Constructors
    // =========================

    protected Consultation() {
    }

    public UUID getId() {
        return id;
    }

    public GuestSession getGuestSession() {
        return guestSession;
    }

    public Account getAccount() {
        return account;
    }

    public ConsultationCategory getCategory() {
        return category;
    }

    public ConsultationScenario getScenario() {
        return scenario;
    }

    public String getSituationText() {
        return situationText;
    }

    public ConsultationStatus getStatus() {
        return status;
    }

    public ConsultationStep getCurrentStep() {
        return currentStep;
    }

    public long getCaseInputRevision() {
        return caseInputRevision;
    }

    public long getFollowUpAnswerRevision() {
        return followUpAnswerRevision;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }

    public int getInformationSupplementCount() {
        return informationSupplementCount;
    }
}
