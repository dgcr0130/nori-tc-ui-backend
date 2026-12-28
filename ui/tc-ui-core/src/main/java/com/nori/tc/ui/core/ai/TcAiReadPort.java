package com.nori.tc.ui.core.ai;

import com.nori.tc.ui.core.port.db.EqpQueryPort.EqpRuntimeStateView;
import com.nori.tc.ui.domain.eqp.UiEqp;
import com.nori.tc.ui.domain.model.UiModel;
import com.nori.tc.ui.domain.model.UiModelParam;
import com.nori.tc.ui.domain.model.UiModelSecsMessage;
import com.nori.tc.ui.domain.model.UiModelSocketMessage;
import com.nori.tc.ui.domain.model.UiModelMesMessage;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/** TC AI 조회의 저장소 경계이며 DB 구현 자료형을 외부로 전달하지 않습니다. */
public interface TcAiReadPort {
    /** Redis 구현과 DB 구현을 별도 Bean으로 연결하는 읽기 경계입니다. */
    interface RedisReads {
        List<TcAiRedisFacts.DlqFact> readDlq(TcAiRedisFacts.Source source, TcAiRedisFacts.ReadBudget budget);

        /** 원천이 알린 보관 정책이며, 알리지 않았거나 값이 잘못됐으면 비어 있습니다. */
        Optional<TcAiRedisFacts.RetentionPolicy> readRetentionPolicy(TcAiRedisFacts.Source source,
                TcAiRedisFacts.ReadBudget budget);

        /** 구간 안의 기록을 최신순으로 {@link TcAiRedisFacts#COMM_LOG_READ_LIMIT}건까지만 읽습니다. */
        List<TcAiRedisFacts.CommLogFact> readCommLogs(TcAiRedisFacts.Source source, String eqp,
                Instant from, Instant to, TcAiRedisFacts.ReadBudget budget);

        /** 다 읽지 않은 구간의 전체 건수와 첫 기록 시각입니다. */
        TcAiRedisFacts.CommLogSpan readCommLogSpan(TcAiRedisFacts.Source source, String eqp,
                Instant from, Instant to, TcAiRedisFacts.ReadBudget budget);

        /** 지금 설비 기록에 적용된 보관 상태이며, 정책을 확인할 수 없으면 비어 있습니다. */
        Optional<TcAiRedisFacts.CommLogRetention> readCommLogRetention(TcAiRedisFacts.Source source, String eqp,
                TcAiRedisFacts.ReadBudget budget);
    }

    Optional<EquipmentFacts> readEquipment(String eqpId);

    /** 설비 존재와 관측 런타임만 조회하며 작업·LOT를 읽지 않습니다. */
    Optional<EqpRuntimeStateView> readConnection(String eqpId);

    /** 호출자가 이미 조회한 지정 설비의 라인 관계를 정확한 키로 읽습니다. */
    Optional<LineFacts> readLine(long lineKey);

    record LineFacts(String lineCode, String lineName, boolean active) {}

    /**
     * 설비 ID이면 그 설비에 연결된 모델을, 그 이름의 설비가 없으면 이름이 같은 모델의 편집본(없으면 최신 버전)을 상세까지 읽습니다.
     * null이면 모든 모델을 상세 없이 읽습니다.
     */
    List<ModelFacts> readModels(String resource);

    record EquipmentFacts(UiEqp eqp, EqpRuntimeStateView runtimeState, List<Work> works) {
        public EquipmentFacts { works = List.copyOf(works); }
    }

    record Work(long workKey, long eqpKey, String workId, String operatorId, Integer stepSeq,
                String workState, OffsetDateTime startTime, OffsetDateTime endTime, String mesMessage,
                OffsetDateTime createdAt, OffsetDateTime updatedAt, List<Lot> lots) {
        public Work { lots = List.copyOf(lots); }
    }

    record Lot(long workLotKey, long workKey, String carrierId, String lotId,
               String parentLotId, String chamberId, OffsetDateTime updatedAt) {}

    record ModelFacts(UiModel model, List<UiModelParam> parameters, List<UiModelSecsMessage> secsMessages,
                      List<UiModelSocketMessage> socketMessages, List<UiModelMesMessage> mesMessages) {
        public ModelFacts {
            parameters = List.copyOf(parameters);
            secsMessages = List.copyOf(secsMessages);
            socketMessages = List.copyOf(socketMessages);
            mesMessages = List.copyOf(mesMessages);
        }
    }
}
