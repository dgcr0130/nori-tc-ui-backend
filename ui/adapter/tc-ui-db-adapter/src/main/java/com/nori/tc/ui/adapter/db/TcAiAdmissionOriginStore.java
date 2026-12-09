package com.nori.tc.ui.adapter.db;

import com.nori.ai.integration.admission.AiAdmissionOriginStore;
import java.util.Objects;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@ConditionalOnProperty(prefix = "nori.ai.integration", name = {"enabled", "admission-origin.enabled"}, havingValue = "true")
public final class TcAiAdmissionOriginStore implements AiAdmissionOriginStore {
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
    private static final RowMapper<Issuance> ISSUANCE = (row, index) -> new Issuance(
            row.getString("idempotency_key"), row.getString("origin_proof"),
            row.getString("path"), row.getString("fingerprint"));

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public TcAiAdmissionOriginStore(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        // 확정된 발급 결과를 응답하기 전에 커밋하고, V10 권한 잠금과 수명을 분리합니다.
        this.transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
    }

    @Override
    public Optional<Issuance> issue(long epoch, String system, String subject, String nonce, Issuance candidate) {
        return Objects.requireNonNull(transaction.execute(status -> {
            if (!lockOpenEpoch(epoch, true)) return Optional.empty();

            // 다른 Pod에서 같은 nonce를 확정했으면 기존 키, 증명, 경로와 지문을 그대로 확인합니다.
            Optional<Issuance> existing = jdbc.query("""
                    SELECT idempotency_key, origin_proof, path, fingerprint
                    FROM public.tc_ai_admission_origin_issuance
                    WHERE epoch = ? AND system_id = ? AND subject = ? AND nonce = ?
                    """, ISSUANCE, epoch, system, subject, nonce).stream().findFirst();
            if (existing.isPresent()) return existing;

            return jdbc.query("""
                    INSERT INTO public.tc_ai_admission_origin_issuance
                        (epoch, system_id, subject, nonce, idempotency_key, origin_proof, path, fingerprint)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    RETURNING idempotency_key, origin_proof, path, fingerprint
                    """, ISSUANCE, epoch, system, subject, nonce, candidate.idempotencyKey(), candidate.originProof(),
                    candidate.path(), candidate.fingerprint()).stream().findFirst();
        }));
    }

    @Override
    public Optional<Issuance> find(long epoch, String system, String subject, String idempotencyKey) {
        return Objects.requireNonNull(transaction.execute(status -> {
            if (!lockOpenEpoch(epoch, false)) return Optional.empty();

            return jdbc.query("""
                    SELECT idempotency_key, origin_proof, path, fingerprint
                    FROM public.tc_ai_admission_origin_issuance
                    WHERE epoch = ? AND system_id = ? AND subject = ? AND idempotency_key = ?
                    """, ISSUANCE, epoch, system, subject, idempotencyKey).stream().findFirst();
        }));
    }

    private boolean lockOpenEpoch(long epoch, boolean issuing) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT public.tc_ai_lock_admission_origin_epoch(?, ?)", Boolean.class, epoch, issuing));
    }
}
