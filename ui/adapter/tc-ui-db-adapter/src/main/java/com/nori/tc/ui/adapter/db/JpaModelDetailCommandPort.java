package com.nori.tc.ui.adapter.db;

import com.nori.tc.db.core.common.PageRequest;
import com.nori.tc.db.core.model.store.TcModelDcopItemStore;
import com.nori.tc.db.core.model.store.TcModelEventIdStore;
import com.nori.tc.db.core.model.store.TcModelMdfStore;
import com.nori.tc.db.core.model.store.TcModelParamStore;
import com.nori.tc.db.core.model.store.TcModelReportIdStore;
import com.nori.tc.db.core.model.store.TcModelMesMessageStore;
import com.nori.tc.db.core.model.store.TcModelSecsMessageStore;
import com.nori.tc.db.core.model.store.TcModelSocketMessageStore;
import com.nori.tc.db.core.model.store.TcModelStore;
import com.nori.tc.db.core.model.store.TcModelMessageFlowStore;
import com.nori.tc.db.core.model.store.TcModelPlcGroupStore;
import com.nori.tc.db.core.model.store.TcModelPlcRegisterStore;
import com.nori.tc.db.core.model.store.TcModelVariableIdStore;
import com.nori.tc.db.core.model.upsert.UpsertTcModelDcopItem;
import com.nori.tc.db.core.model.upsert.UpsertTcModelEventId;
import com.nori.tc.db.core.model.upsert.UpsertTcModelMdf;
import com.nori.tc.db.core.model.upsert.UpsertTcModelParam;
import com.nori.tc.db.core.model.upsert.UpsertTcModelReportId;
import com.nori.tc.db.core.model.upsert.UpsertTcModelMesMessage;
import com.nori.tc.db.core.model.upsert.UpsertTcModelSecsMessage;
import com.nori.tc.db.core.model.upsert.UpsertTcModelSocketMessage;
import com.nori.tc.db.core.model.upsert.UpsertTcModelMessageFlow;
import com.nori.tc.db.core.model.upsert.UpsertTcModelPlcGroup;
import com.nori.tc.db.core.model.upsert.UpsertTcModelPlcRegister;
import com.nori.tc.db.core.model.upsert.UpsertTcModelVariableId;
import com.nori.tc.db.domain.common.model.PlcArea;
import com.nori.tc.db.domain.common.model.PlcDataType;
import com.nori.tc.db.domain.model.TcModelDcopItem;
import com.nori.tc.db.domain.model.TcModelMdf;
import com.nori.tc.db.domain.model.TcModelMessageFlow;
import com.nori.tc.db.domain.model.TcModelPlcGroup;
import com.nori.tc.db.domain.model.TcModelPlcRegister;
import com.nori.tc.db.domain.plc.PlcAreaDataTypeValidator;
import com.nori.tc.db.domain.plc.PlcRegisterLayoutValidator;
import com.nori.tc.ui.adapter.db.mapper.UiDomainEnumMapper;
import com.nori.tc.ui.adapter.db.mapper.UiModelDbMapper;
import com.nori.tc.ui.core.exception.UiBadRequestException;
import com.nori.tc.ui.core.exception.UiNotFoundException;
import com.nori.tc.ui.core.port.db.ModelDetailCommandPort;
import com.nori.tc.ui.domain.common.model.UiDcopCollectionRule;
import com.nori.tc.ui.domain.common.model.UiVariableIdType;
import com.nori.tc.ui.domain.model.UiModelMdf;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * {@link ModelDetailCommandPort}의 DB Store 기반 구현체입니다.
 *
 * <p>일반 상세 테이블은 node 단위 전체 교체 저장을 사용하고,
 * MDF는 UTF-8/XML 정합성 검증 후 저장합니다.</p>
 */
@Repository
public class JpaModelDetailCommandPort implements ModelDetailCommandPort {

    private static final Logger log = LoggerFactory.getLogger(JpaModelDetailCommandPort.class);
    private static final int DETAIL_PAGE_LIMIT = 500;

    // plc-group message_name 은 gateway 가 Kafka eventType(metadata.eventType)으로 그대로 발행하고
    // Business 가 KafkaEventTypeNamingPolicy 로 검증한다 — 위반 시 Business 가 폴링 메시지를 거부(silent drop)한다.
    // 그래서 저장 시점에 동일 규칙으로 선검증해 잘못된 이름이 저장되는 것을 막는다.
    // 원본 패턴: com.nori.common.messaging.kafka.policy.KafkaEventTypeNamingPolicy.DEFAULT_EVENT_TYPE_PATTERN
    private static final Pattern PLC_GROUP_MESSAGE_NAME_PATTERN =
            Pattern.compile("^[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)*$");

    private final TcModelStore modelStore;
    private final TcModelParamStore modelParamStore;
    private final TcModelSecsMessageStore modelSecsMessageStore;
    private final TcModelSocketMessageStore modelSocketMessageStore;
    private final TcModelMesMessageStore modelMesMessageStore;
    private final TcModelVariableIdStore modelVariableIdStore;
    private final TcModelReportIdStore modelReportIdStore;
    private final TcModelEventIdStore modelEventIdStore;
    private final TcModelMessageFlowStore modelMessageFlowStore;
    private final TcModelMdfStore modelMdfStore;
    private final TcModelDcopItemStore modelDcopItemStore;
    private final TcModelPlcGroupStore modelPlcGroupStore;
    private final TcModelPlcRegisterStore modelPlcRegisterStore;

    /**
     * 필수 의존성을 초기화합니다.
     */
    public JpaModelDetailCommandPort(
            final TcModelStore modelStore,
            final TcModelParamStore modelParamStore,
            final TcModelSecsMessageStore modelSecsMessageStore,
            final TcModelSocketMessageStore modelSocketMessageStore,
            final TcModelMesMessageStore modelMesMessageStore,
            final TcModelVariableIdStore modelVariableIdStore,
            final TcModelReportIdStore modelReportIdStore,
            final TcModelEventIdStore modelEventIdStore,
            final TcModelMessageFlowStore modelMessageFlowStore,
            final TcModelMdfStore modelMdfStore,
            final TcModelDcopItemStore modelDcopItemStore,
            final TcModelPlcGroupStore modelPlcGroupStore,
            final TcModelPlcRegisterStore modelPlcRegisterStore
    ) {
        this.modelStore = Objects.requireNonNull(modelStore, "modelStore is null");
        this.modelParamStore = Objects.requireNonNull(modelParamStore, "modelParamStore is null");
        this.modelSecsMessageStore = Objects.requireNonNull(modelSecsMessageStore, "modelSecsMessageStore is null");
        this.modelSocketMessageStore = Objects.requireNonNull(modelSocketMessageStore, "modelSocketMessageStore is null");
        this.modelMesMessageStore = Objects.requireNonNull(modelMesMessageStore, "modelMesMessageStore is null");
        this.modelVariableIdStore = Objects.requireNonNull(modelVariableIdStore, "modelVariableIdStore is null");
        this.modelReportIdStore = Objects.requireNonNull(modelReportIdStore, "modelReportIdStore is null");
        this.modelEventIdStore = Objects.requireNonNull(modelEventIdStore, "modelEventIdStore is null");
        this.modelMessageFlowStore = Objects.requireNonNull(modelMessageFlowStore, "modelMessageFlowStore is null");
        this.modelMdfStore = Objects.requireNonNull(modelMdfStore, "modelMdfStore is null");
        this.modelDcopItemStore = Objects.requireNonNull(modelDcopItemStore, "modelDcopItemStore is null");
        this.modelPlcGroupStore = Objects.requireNonNull(modelPlcGroupStore, "modelPlcGroupStore is null");
        this.modelPlcRegisterStore = Objects.requireNonNull(modelPlcRegisterStore, "modelPlcRegisterStore is null");
        log.info("JpaModelDetailCommandPort initialized.");
    }

    /**
     * 일반 상세 테이블 row를 node 단위 전체 교체 방식으로 저장합니다.
     */
    @Override
    @Transactional
    public void saveDetailRows(
            final long modelVersionKey,
            final String detailNode,
            final List<DetailRowCommand> rows
    ) {
        validateModelVersionKey(modelVersionKey);
        ensureModelExists(modelVersionKey);

        final String normalizedNode = normalizeRequiredText(detailNode, "detailNode").toLowerCase(Locale.ROOT);
        final List<DetailRowCommand> normalizedRows = List.copyOf(rows == null ? List.of() : rows);

        switch (normalizedNode) {
            case "model-parameter" -> replaceModelParams(modelVersionKey, normalizedRows);
            case "secs-message" -> replaceSecsMessages(modelVersionKey, normalizedRows);
            case "socket-message" -> replaceSocketMessages(modelVersionKey, normalizedRows);
            case "mes-message" -> replaceMesMessages(modelVersionKey, normalizedRows);
            case "variableides" -> replaceVariableIds(modelVersionKey, normalizedRows);
            case "reportides" -> replaceReportIds(modelVersionKey, normalizedRows);
            case "eventides" -> replaceEventIds(modelVersionKey, normalizedRows);
            case "workflow" -> replaceWorkflows(modelVersionKey, normalizedRows);
            case "dcop-itemes" -> replaceDcopItems(modelVersionKey, normalizedRows);
            case "plc-group" -> replacePlcGroups(modelVersionKey, normalizedRows);
            case "plc-register" -> replacePlcRegisters(modelVersionKey, normalizedRows);
            case "mdf" -> throw new UiBadRequestException("MDF는 upload API를 사용해 주세요.");
            default -> throw new UiBadRequestException("지원하지 않는 상세 노드입니다.");
        }

        log.info("모델 상세 row 저장 완료. modelVersionKey={}, detailNode={}, rowCount={}",
                modelVersionKey, normalizedNode, normalizedRows.size());
    }

    /**
     * UTF-8 XML 형식 검증을 통과한 MDF를 저장합니다.
     */
    @Override
    @Transactional
    public UiModelMdf saveMdf(final long modelVersionKey, final String mdfName, final byte[] mdfFile) {
        validateModelVersionKey(modelVersionKey);
        final String normalizedMdfName = normalizeRequiredText(mdfName, "mdfName");
        final String normalizedXml = decodeUtf8Xml(mdfFile);

        ensureModelExists(modelVersionKey);
        validateXmlWellFormed(normalizedXml, modelVersionKey, normalizedMdfName);

        return storeMdf(modelVersionKey, normalizedMdfName, normalizedXml.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 같은 형식 검증을 거친 MDF 파일을 BOM까지 받은 그대로 저장합니다.
     */
    @Override
    @Transactional
    public void replaceMdfFile(final long modelVersionKey, final String mdfName, final byte[] mdfFile) {
        validateModelVersionKey(modelVersionKey);
        final String normalizedMdfName = normalizeRequiredText(mdfName, "mdfName");
        ensureModelExists(modelVersionKey);
        validateXmlWellFormed(decodeUtf8Xml(mdfFile), modelVersionKey, normalizedMdfName);
        storeMdf(modelVersionKey, normalizedMdfName, mdfFile);
    }

    private UiModelMdf storeMdf(final long modelVersionKey, final String mdfName, final byte[] mdfFile) {
        final Optional<TcModelMdf> existingMdf = modelMdfStore.findByModelVersionKey(modelVersionKey);
        final UpsertTcModelMdf command = new UpsertTcModelMdf(
                existingMdf.map(TcModelMdf::mdfKey).orElse(null),
                modelVersionKey,
                mdfName,
                mdfFile
        );

        final TcModelMdf saved = modelMdfStore.upsert(command);
        log.info("MDF 저장 완료. modelVersionKey={}, mdfKey={}, mdfName={}, updatedAt={}",
                modelVersionKey, saved.mdfKey(), saved.mdfName(), resolveUpdatedAt(saved));
        return UiModelDbMapper.toDomain(saved);
    }

    /**
     * model parameter node를 교체 저장합니다.
     */
    private void replaceModelParams(final long modelVersionKey, final List<DetailRowCommand> rows) {
        loadAllByModelVersionKey(modelVersionKey, modelParamStore::findAllByModelVersionKey)
                .forEach(param -> modelParamStore.deleteByModelParamKey(param.modelParamKey()));

        rows.forEach(row -> modelParamStore.upsert(new UpsertTcModelParam(
                modelVersionKey,
                requiredCell(row, 0, "paramName"),
                optionalCell(row, 1),
                optionalCell(row, 2)
        )));
    }

    /**
     * secs message node를 교체 저장합니다.
     *
     * <p>컬럼 인덱스: [0]=secsMsgName, [1]=description</p>
     */
    private void replaceSecsMessages(final long modelVersionKey, final List<DetailRowCommand> rows) {
        loadAllByModelVersionKey(modelVersionKey, modelSecsMessageStore::findAllByModelVersionKey)
                .forEach(message -> modelSecsMessageStore.deleteBySecsMsgKey(message.secsMsgKey()));

        rows.forEach(row -> modelSecsMessageStore.upsert(new UpsertTcModelSecsMessage(
                null,
                modelVersionKey,
                requiredCell(row, 0, "secsMsgName"),
                optionalCell(row, 1)
        )));
    }

    /**
     * mes message node를 교체 저장합니다.
     *
     * <p>컬럼 인덱스: [0]=mesMsgName, [1]=description</p>
     */
    private void replaceMesMessages(final long modelVersionKey, final List<DetailRowCommand> rows) {
        loadAllByModelVersionKey(modelVersionKey, modelMesMessageStore::findAllByModelVersionKey)
                .forEach(message -> modelMesMessageStore.deleteByMesMsgKey(message.mesMsgKey()));

        rows.forEach(row -> modelMesMessageStore.upsert(new UpsertTcModelMesMessage(
                null,
                modelVersionKey,
                requiredCell(row, 0, "mesMsgName"),
                optionalCell(row, 1)
        )));
    }

    /**
     * socket message node를 교체 저장합니다.
     *
     * <p>컬럼 인덱스: [0]=socketMsgName, [1]=description</p>
     */
    private void replaceSocketMessages(final long modelVersionKey, final List<DetailRowCommand> rows) {
        loadAllByModelVersionKey(modelVersionKey, modelSocketMessageStore::findAllByModelVersionKey)
                .forEach(message -> modelSocketMessageStore.deleteByModelVersionKeySocketMsgName(
                        modelVersionKey,
                        message.socketMsgName()
                ));

        rows.forEach(row -> modelSocketMessageStore.upsert(new UpsertTcModelSocketMessage(
                modelVersionKey,
                requiredCell(row, 0, "socketMsgName"),
                optionalCell(row, 1),
                null
        )));
    }

    /**
     * variable id node를 교체 저장합니다.
     */
    private void replaceVariableIds(final long modelVersionKey, final List<DetailRowCommand> rows) {
        loadAllByModelVersionKey(modelVersionKey, modelVariableIdStore::findAllByModelVersionKey)
                .forEach(variableId -> modelVariableIdStore.deleteByVariableKey(variableId.variableKey()));

        rows.forEach(row -> modelVariableIdStore.upsert(new UpsertTcModelVariableId(
                modelVersionKey,
                UiDomainEnumMapper.toDbVariableIdType(
                        parseRequiredEnum(requiredCell(row, 1, "variableIdType"), UiVariableIdType.class, "variableIdType")
                ),
                requiredCell(row, 0, "variableId"),
                optionalCell(row, 2)
        )));
    }

    /**
     * report id node를 교체 저장합니다.
     */
    private void replaceReportIds(final long modelVersionKey, final List<DetailRowCommand> rows) {
        loadAllByModelVersionKey(modelVersionKey, modelReportIdStore::findAllByModelVersionKey)
                .forEach(reportId -> modelReportIdStore.deleteByReportKey(reportId.reportKey()));

        rows.forEach(row -> modelReportIdStore.upsert(new UpsertTcModelReportId(
                modelVersionKey,
                requiredCell(row, 0, "reportId"),
                optionalCell(row, 1),
                parseBooleanCell(optionalCell(row, 2), "enabled"),
                optionalCell(row, 3)
        )));
    }

    /**
     * event id node를 교체 저장합니다.
     */
    private void replaceEventIds(final long modelVersionKey, final List<DetailRowCommand> rows) {
        loadAllByModelVersionKey(modelVersionKey, modelEventIdStore::findAllByModelVersionKey)
                .forEach(eventId -> modelEventIdStore.deleteByEventKey(eventId.eventKey()));

        rows.forEach(row -> modelEventIdStore.upsert(new UpsertTcModelEventId(
                modelVersionKey,
                requiredCell(row, 0, "eventId"),
                optionalCell(row, 1),
                optionalCell(row, 3),
                parseBooleanCell(optionalCell(row, 2), "enabled")
        )));
    }

    /**
     * workflow node를 id-aware upsert 방식으로 저장합니다.
     *
     * <p>요청 row 의 id 가 비어 있으면 새 row 로 INSERT, 기존 PK 와 일치하면
     * 그 PK 기반으로 UPDATE, 응답에 포함되지 않은 기존 row 는 DELETE 한다.
     * flowId = message_flow_key anchor stability 를 보장하기 위한 정책이다.</p>
     */
    private void replaceWorkflows(final long modelVersionKey, final List<DetailRowCommand> rows) {
        final Map<Long, TcModelMessageFlow> existingByKey =
                loadAllByModelVersionKey(modelVersionKey, modelMessageFlowStore::findAllByModelVersionKey)
                        .stream()
                        .collect(Collectors.toMap(TcModelMessageFlow::messageFlowKey, Function.identity()));

        final Set<Long> retainedKeys = new HashSet<>();
        // 키 없이 온 행은 저장소가 이름으로 기존 행을 찾아 고칩니다. 그 행을 요청에 없는 행으로 보고 지우면 안 됩니다.
        final Set<List<String>> namesWithoutKey = new HashSet<>();
        for (final DetailRowCommand row : rows) {
            final Long messageFlowKey = resolveExistingKey(row, existingByKey.keySet(), "workflow");
            if (messageFlowKey != null) {
                retainedKeys.add(messageFlowKey);
            } else {
                namesWithoutKey.add(List.of(requiredCell(row, 0, "workflowName"), requiredCell(row, 1, "messageName")));
            }
            modelMessageFlowStore.upsert(new UpsertTcModelMessageFlow(
                    messageFlowKey,
                    modelVersionKey,
                    requiredCell(row, 0, "workflowName"),
                    requiredCell(row, 1, "messageName"),
                    optionalCell(row, 2),
                    optionalCell(row, 3),
                    optionalCell(row, 4),
                    requiredCell(row, 5, "actionName"),
                    optionalCell(row, 6)
            ));
        }

        existingByKey.values().stream()
                .filter(flow -> !retainedKeys.contains(flow.messageFlowKey())
                        && !namesWithoutKey.contains(List.of(flow.workflowName(), flow.messageName())))
                .map(TcModelMessageFlow::messageFlowKey)
                .forEach(modelMessageFlowStore::deleteByMessageFlowKey);
    }

    /**
     * dcop item node를 id-aware upsert 방식으로 저장합니다.
     *
     * <p>Controller 계층에서 SOCKET 모델의 경우 5개 values를 6개(SECS 기준)로 확장한 후
     * 이 메서드에 전달하므로, 항상 SECS 기준 인덱스를 사용합니다.</p>
     *
     * <p>요청 row 의 id 가 비어 있으면 새 row 로 INSERT, 기존 PK 와 일치하면
     * 그 PK 기반으로 UPDATE, 응답에 포함되지 않은 기존 row 는 DELETE 한다.
     * dcop_item_key anchor stability 를 보장하기 위한 정책이다.</p>
     *
     * <p>컬럼 인덱스 (확장 후 공통):
     * [0]=dcopItemName, [1]=eventId, [2]=variableId,
     * [3]=collectionRule, [4]=calculationRule, [5]=orderRule.
     * workflow_name 컬럼은 N:M join table {@code tc_model_message_flow_dcop_item} 으로 분리됨.</p>
     */
    private void replaceDcopItems(final long modelVersionKey, final List<DetailRowCommand> rows) {
        final Map<Long, TcModelDcopItem> existingByKey =
                loadAllByModelVersionKey(modelVersionKey, modelDcopItemStore::findAllByModelVersionKey)
                        .stream()
                        .collect(Collectors.toMap(TcModelDcopItem::dcopItemKey, Function.identity()));

        final Set<Long> retainedKeys = new HashSet<>();
        // 키 없이 온 행은 저장소가 이름으로 기존 행을 찾아 고칩니다. 그 행을 요청에 없는 행으로 보고 지우면 안 됩니다.
        final Set<String> namesWithoutKey = new HashSet<>();
        for (final DetailRowCommand row : rows) {
            final Long dcopItemKey = resolveExistingKey(row, existingByKey.keySet(), "dcop");
            if (dcopItemKey != null) {
                retainedKeys.add(dcopItemKey);
            } else {
                namesWithoutKey.add(requiredCell(row, 0, "dcopItemName"));
            }
            modelDcopItemStore.upsert(new UpsertTcModelDcopItem(
                    dcopItemKey,
                    modelVersionKey,
                    requiredCell(row, 0, "dcopItemName"),
                    optionalCell(row, 1),    // eventId
                    optionalCell(row, 2),    // variableId
                    UiDomainEnumMapper.toDbDcopCollectionRule(
                            parseOptionalEnum(optionalCell(row, 3), UiDcopCollectionRule.class, "collectionRule")
                    ),
                    optionalCell(row, 4),    // calculationRule (자유 텍스트)
                    parseOptionalInteger(optionalCell(row, 5), "orderRule")
            ));
        }

        existingByKey.values().stream()
                .filter(item -> !retainedKeys.contains(item.dcopItemKey()) && !namesWithoutKey.contains(item.dcopItemName()))
                .map(TcModelDcopItem::dcopItemKey)
                .forEach(modelDcopItemStore::deleteByDcopItemKey);
    }

    /**
     * plc-group node 를 message_name(자연키) 기준으로 저장합니다.
     *
     * <p>tc_model_plc_group 은 자식 tc_model_plc_register 를 FK CASCADE 로 가지므로 일반 노드의
     * "전체 삭제 후 재삽입" 방식을 쓰면 그룹 저장 시 레지스터가 전부 사라진다. 그래서 surrogate key
     * 가 아닌 <b>(model_version_key, message_name) 자연키 upsert</b> 로 처리해, 동일 message_name 의
     * 기존 그룹은 UPDATE(group_key 보존 → 자식 레지스터 생존) 하고, 요청에 없는 그룹만 삭제한다(삭제 시
     * 그 그룹의 레지스터는 CASCADE 로 함께 제거 — 의도된 동작).</p>
     *
     * <p>한계: 그룹 rename(같은 행의 message_name 변경)은 신규 그룹 생성 + 옛 그룹 삭제로 처리되어 옛
     * 그룹의 레지스터가 CASCADE 삭제된다(PoC 수용 — register 노드에서 재정의).</p>
     *
     * <p>컬럼 인덱스: [0]=messageName, [1]=area, [2]=startAddress, [3]=readCount,
     * [4]=pollPeriodMs, [5]=addressQualifier, [6]=description</p>
     */
    private void replacePlcGroups(final long modelVersionKey, final List<DetailRowCommand> rows) {
        final Set<String> requestMessageNames = new LinkedHashSet<>();
        for (final DetailRowCommand row : rows) {
            final String messageName = requiredCell(row, 0, "messageName");
            if (!PLC_GROUP_MESSAGE_NAME_PATTERN.matcher(messageName).matches()) {
                throw new UiBadRequestException(
                        "PLC 그룹 message_name 형식이 올바르지 않습니다(대문자로 시작, 대문자/숫자/언더스코어만 허용): " + messageName);
            }
            if (!requestMessageNames.add(messageName)) {
                throw new UiBadRequestException("PLC 그룹 message_name 이 중복되었습니다: " + messageName);
            }
            modelPlcGroupStore.upsert(new UpsertTcModelPlcGroup(
                    null,
                    modelVersionKey,
                    messageName,
                    parseRequiredEnum(requiredCell(row, 1, "area"), PlcArea.class, "area"),
                    parseRequiredInteger(requiredCell(row, 2, "startAddress"), "startAddress"),
                    parseRequiredInteger(requiredCell(row, 3, "readCount"), "readCount"),
                    optionalCell(row, 5),
                    parseRequiredInteger(requiredCell(row, 4, "pollPeriodMs"), "pollPeriodMs"),
                    optionalCell(row, 6)
            ));
        }

        modelPlcGroupStore.findAllByModelVersionKey(modelVersionKey).stream()
                .filter(group -> !requestMessageNames.contains(group.messageName()))
                .forEach(group -> modelPlcGroupStore.deleteByGroupKey(group.groupKey()));
    }

    /**
     * plc-register node 를 저장합니다.
     *
     * <p>UI 평면 테이블의 각 행 첫 컬럼은 소속 그룹의 message_name 이며, 이를 모델의 group_key 로 해석한다.
     * register 는 leaf 라 그룹 단위 "전체 삭제 후 재삽입" 으로 저장한다 — 모델의 모든 그룹 레지스터를 비우고
     * 요청 행으로 재구성(authoritative reset).</p>
     *
     * <p>저장 전 검증: 그룹마다 (a) {@link PlcAreaDataTypeValidator}(area↔data_type 호환, 선행),
     * (b) {@link PlcRegisterLayoutValidator}(word_offset 윈도우/겹침/상한). 위반 시 {@link UiBadRequestException}.</p>
     *
     * <p>컬럼 인덱스: [0]=group(messageName), [1]=wordOffset, [2]=variableName, [3]=dataType,
     * [4]=length, [5]=bitIndex, [6]=byteIndex, [7]=byteOrder, [8]=wordOrder, [9]=scale,
     * [10]=bcdSigned, [11]=charEncoding, [12]=description</p>
     */
    private void replacePlcRegisters(final long modelVersionKey, final List<DetailRowCommand> rows) {
        final List<TcModelPlcGroup> groups = modelPlcGroupStore.findAllByModelVersionKey(modelVersionKey);
        final Map<String, TcModelPlcGroup> groupsByName = groups.stream()
                .collect(Collectors.toMap(TcModelPlcGroup::messageName, Function.identity()));
        final Map<Long, TcModelPlcGroup> groupsByKey = groups.stream()
                .collect(Collectors.toMap(TcModelPlcGroup::groupKey, Function.identity()));

        // 그룹별 검증용 도메인 목록과 upsert 입력을 함께 만든다(검증 통과 후에만 영속).
        final Map<Long, List<TcModelPlcRegister>> registersByGroupKey = new LinkedHashMap<>();
        final List<UpsertTcModelPlcRegister> upserts = new ArrayList<>();
        int rowNumber = 0;
        for (final DetailRowCommand row : rows) {
            rowNumber++;
            final String groupMessageName = requiredCell(row, 0, "group");
            final TcModelPlcGroup group = groupsByName.get(groupMessageName);
            if (group == null) {
                throw new UiBadRequestException(
                        "존재하지 않는 PLC 그룹입니다: " + groupMessageName + ". 먼저 PLC Group 을 저장해 주세요.");
            }

            final TcModelPlcRegister register = plcRegister(row, group.groupKey(), "modelVersionKey=" + modelVersionKey + ", "
                    + rowNumber + "행, group=" + groupMessageName + ", ");

            try {
                PlcAreaDataTypeValidator.validate(group.area(), register.dataType(), register.bitIndex());
            } catch (IllegalArgumentException e) {
                throw new UiBadRequestException("PLC register area/data_type 검증 실패: " + e.getMessage(), e);
            }

            registersByGroupKey.computeIfAbsent(group.groupKey(), key -> new ArrayList<>())
                    .add(register);
            upserts.add(new UpsertTcModelPlcRegister(
                    null, group.groupKey(), register.wordOffset(), register.variableName(), register.dataType(), register.length(),
                    register.bitIndex(), register.byteIndex(), register.byteOrder(), register.wordOrder(), register.scale(),
                    register.bcdSigned(), register.charEncoding(), register.description()));
        }

        for (final Map.Entry<Long, List<TcModelPlcRegister>> entry : registersByGroupKey.entrySet()) {
            final TcModelPlcGroup group = groupsByKey.get(entry.getKey());
            try {
                PlcRegisterLayoutValidator.validate(group.area(), group.readCount(), entry.getValue());
            } catch (IllegalArgumentException e) {
                throw new UiBadRequestException("PLC register 레이아웃 검증 실패: " + e.getMessage(), e);
            }
        }

        groups.forEach(group -> modelPlcRegisterStore.deleteAllByGroupKey(group.groupKey()));
        upserts.forEach(modelPlcRegisterStore::upsert);
    }

    /**
     * plc-register row 하나를 저장할 값으로 읽습니다.
     *
     * @param context 순서 코드가 틀렸을 때 이유에 넣는 위치
     */
    private static TcModelPlcRegister plcRegister(final DetailRowCommand row, final long groupKey, final String context) {
        final int wordOffset = parseRequiredInteger(requiredCell(row, 1, "wordOffset"), "wordOffset");
        final String variableName = requiredCell(row, 2, "variableName");
        final PlcDataType dataType = parseRequiredEnum(
                requiredCell(row, 3, "dataType"), PlcDataType.class, "dataType");
        final Integer length = parseOptionalInteger(optionalCell(row, 4), "length");
        final Integer bitIndex = parseOptionalInteger(optionalCell(row, 5), "bitIndex");
        final Integer byteIndex = parseOptionalInteger(optionalCell(row, 6), "byteIndex");
        final String orderContext = context + "variableName=" + variableName;
        final String byteOrder = PlcRegisterOrder.normalizeOptional(cell(row, 7), orderContext + ", byteOrder(8열)");
        final String wordOrder = PlcRegisterOrder.normalizeOptional(cell(row, 8), orderContext + ", wordOrder(9열)");
        final Double scale = parseOptionalDouble(optionalCell(row, 9), "scale");
        final Boolean bcdSigned = parseOptionalBoolean(optionalCell(row, 10), "bcdSigned");
        return new TcModelPlcRegister(0L, groupKey, wordOffset, variableName, dataType, length, bitIndex, byteIndex,
                byteOrder, wordOrder, scale, bcdSigned, optionalCell(row, 11), optionalCell(row, 12), null);
    }

    @Override
    public List<PlcProblem> findPlcProblems(final List<DetailRowCommand> groups, final List<DetailRowCommand> registers) {
        final Map<String, List<DetailRowCommand>> registersByGroup = registers.stream()
                .collect(Collectors.groupingBy(row -> requiredCell(row, 0, "group")));
        final List<PlcProblem> problems = new ArrayList<>();
        for (final DetailRowCommand row : groups) {
            final String name = requiredCell(row, 0, "messageName");
            if (!PLC_GROUP_MESSAGE_NAME_PATTERN.matcher(name).matches()) {
                problems.add(new PlcProblem(name, null,
                        "이름은 대문자로 시작하고 대문자, 숫자, 밑줄만 쓸 수 있습니다. 밑줄은 이어 쓰거나 끝에 둘 수 없습니다."));
            }
            final PlcArea area = findEnum(cell(row, 1), PlcArea.class);
            if (area == null) {
                problems.add(new PlcProblem(name, null, "area 값은 " + codes(PlcArea.values()) + " 가운데 하나여야 합니다."));
                continue;
            }
            final int readCount = parseRequiredInteger(requiredCell(row, 3, "readCount"), "readCount");
            if (!fits(area, readCount, List.of())) {
                problems.add(new PlcProblem(name, null, area + " 영역의 readCount는 1부터 " + area.maxReadCount() + "까지입니다."));
                continue;
            }
            problems.addAll(findRegisterProblems(name, area, readCount, registersByGroup.getOrDefault(name, List.of())));
        }
        return problems;
    }

    /** 한 그룹의 레지스터마다 첫 번째 이유 하나를 찾습니다. */
    private static List<PlcProblem> findRegisterProblems(
            final String groupName, final PlcArea area, final int readCount, final List<DetailRowCommand> rows) {
        final List<PlcProblem> problems = new ArrayList<>();
        final List<TcModelPlcRegister> placed = new ArrayList<>();
        for (final DetailRowCommand row : rows) {
            String reason = registerCodeProblem(row);
            if (reason == null) {
                final TcModelPlcRegister register = plcRegister(row, 0L, "");
                reason = registerProblem(area, readCount, register);
                if (reason == null) {
                    placed.add(register);
                }
            }
            if (reason != null) {
                problems.add(new PlcProblem(groupName, requiredCell(row, 2, "variableName"), reason));
            }
        }
        if (fits(area, readCount, placed)) {
            return problems;
        }
        for (int index = 1; index < placed.size(); index++) {
            final TcModelPlcRegister register = placed.get(index);
            placed.subList(0, index).stream().filter(other -> !fits(area, readCount, List.of(other, register))).findFirst()
                    .ifPresent(other -> problems.add(new PlcProblem(groupName, register.variableName(),
                            "wordOffset " + register.wordOffset() + "부터 차지하는 자리가 '" + other.variableName() + "'(wordOffset "
                                    + other.wordOffset() + ")와 겹칩니다.")));
        }
        return problems;
    }

    private static String registerCodeProblem(final DetailRowCommand row) {
        if (findEnum(cell(row, 3), PlcDataType.class) == null) {
            return "dataType 값은 " + codes(PlcDataType.values()) + " 가운데 하나여야 합니다.";
        }
        if (optionalCell(row, 7) != null && findEnum(cell(row, 7), PlcRegisterOrder.class) == null) {
            return "byteOrder 값은 " + codes(PlcRegisterOrder.values()) + " 가운데 하나여야 합니다.";
        }
        if (optionalCell(row, 8) != null && findEnum(cell(row, 8), PlcRegisterOrder.class) == null) {
            return "wordOrder 값은 " + codes(PlcRegisterOrder.values()) + " 가운데 하나여야 합니다.";
        }
        return null;
    }

    private static String registerProblem(final PlcArea area, final int readCount, final TcModelPlcRegister register) {
        if (!typeAllowed(area, register.dataType(), register.bitIndex())) {
            return typeAllowed(area, register.dataType(), null)
                    ? area + " 영역에서는 bitIndex를 비워야 합니다. wordOffset이 비트의 위치입니다."
                    : area + " 영역에서 쓸 수 있는 dataType은 " + Arrays.stream(PlcDataType.values())
                            .filter(type -> typeAllowed(area, type, null)).map(Enum::name).collect(Collectors.joining(", ")) + "입니다.";
        }
        // 아주 큰 수는 검증기 안에서 자리를 더할 때 int를 넘으므로 먼저 거릅니다.
        final boolean tooLarge = register.wordOffset() >= readCount || register.length() != null && register.length() > readCount;
        return tooLarge || !fits(area, readCount, List.of(register))
                ? "wordOffset " + register.wordOffset() + "부터 차지하는 자리가 그룹이 읽는 범위(readCount " + readCount + ")를 벗어납니다."
                : null;
    }

    private static boolean typeAllowed(final PlcArea area, final PlcDataType type, final Integer bitIndex) {
        try {
            PlcAreaDataTypeValidator.validate(area, type, bitIndex);
            return true;
        } catch (IllegalArgumentException refused) {
            return false;
        }
    }

    private static boolean fits(final PlcArea area, final int readCount, final List<TcModelPlcRegister> registers) {
        try {
            PlcRegisterLayoutValidator.validate(area, readCount, registers);
            return true;
        } catch (IllegalArgumentException refused) {
            return false;
        }
    }

    /** 없는 값이면 null입니다. */
    private static <T extends Enum<T>> T findEnum(final String value, final Class<T> type) {
        return Arrays.stream(type.getEnumConstants())
                .filter(candidate -> value != null && candidate.name().equalsIgnoreCase(value.trim())).findFirst().orElse(null);
    }

    private static String codes(final Enum<?>[] values) {
        return Arrays.stream(values).map(Enum::name).collect(Collectors.joining(", "));
    }

    /**
     * 요청 row 의 id 를 기존 PK 집합 안에서 해석한다.
     *
     * <p>id 가 null/blank 이면 신규 INSERT 로 간주해 null 반환. 숫자 파싱 실패 시 400,
     * 존재하지 않는 PK 참조 시에도 400 으로 거부한다.</p>
     *
     * @param row 요청 row
     * @param existingKeys 현재 model_version 의 기존 PK 집합
     * @param nodeLabel 에러 메시지에 사용할 노드 식별자 (예: "workflow", "dcop")
     * @return 매칭된 기존 PK, 혹은 신규 INSERT 인 경우 null
     */
    private static Long resolveExistingKey(
            final DetailRowCommand row,
            final Set<Long> existingKeys,
            final String nodeLabel
    ) {
        final String rawId = row == null ? null : row.id();
        final String normalized = normalizeOptionalText(rawId);
        if (normalized == null) {
            return null;
        }
        final long parsed;
        try {
            parsed = Long.parseLong(normalized);
        } catch (NumberFormatException e) {
            throw new UiBadRequestException(nodeLabel + " row id 형식이 올바르지 않습니다.", e);
        }
        if (!existingKeys.contains(parsed)) {
            throw new UiBadRequestException("존재하지 않는 " + nodeLabel + " row id 입니다.");
        }
        return parsed;
    }

    /**
     * 대상 모델이 존재하는지 확인합니다.
     */
    private void ensureModelExists(final long modelVersionKey) {
        if (modelStore.findByModelVersionKey(modelVersionKey).isEmpty()) {
            throw new UiNotFoundException("모델을 찾을 수 없습니다.");
        }
    }

    /**
     * modelVersionKey 유효성을 검증합니다.
     */
    private static void validateModelVersionKey(final long modelVersionKey) {
        if (modelVersionKey <= 0L) {
            throw new UiBadRequestException("modelVersionKey는 1 이상이어야 합니다.");
        }
    }

    /**
     * 필수 문자열을 trim 기반으로 정규화합니다.
     */
    private static String normalizeRequiredText(final String value, final String fieldName) {
        final String normalized = normalizeOptionalText(value);
        if (normalized == null) {
            throw new UiBadRequestException(fieldName + "은 비어 있을 수 없습니다.");
        }
        return normalized;
    }

    /**
     * 선택 문자열은 trim 후 blank면 null로 정규화합니다.
     */
    private static String normalizeOptionalText(final String value) {
        if (value == null) {
            return null;
        }
        final String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }

    /**
     * row의 특정 셀 값을 null-safe하게 조회합니다.
     */
    private static String cell(final DetailRowCommand row, final int index) {
        if (row == null || row.values() == null || index < 0 || index >= row.values().size()) {
            return null;
        }
        return row.values().get(index);
    }

    /**
     * 필수 셀 값을 조회합니다.
     */
    private static String requiredCell(final DetailRowCommand row, final int index, final String fieldName) {
        return normalizeRequiredText(cell(row, index), fieldName);
    }

    /**
     * 선택 셀 값을 조회합니다.
     */
    private static String optionalCell(final DetailRowCommand row, final int index) {
        return normalizeOptionalText(cell(row, index));
    }

    /**
     * 문자열 boolean 셀을 파싱합니다.
     */
    private static boolean parseBooleanCell(final String value, final String fieldName) {
        final String normalized = normalizeOptionalText(value);
        if (normalized == null) {
            return false;
        }

        return switch (normalized.toLowerCase(Locale.ROOT)) {
            case "true", "1", "y", "yes" -> true;
            case "false", "0", "n", "no" -> false;
            default -> throw new UiBadRequestException(fieldName + " 값이 올바르지 않습니다.");
        };
    }

    /**
     * 선택 정수 셀을 파싱합니다.
     */
    private static Integer parseOptionalInteger(final String value, final String fieldName) {
        final String normalized = normalizeOptionalText(value);
        if (normalized == null) {
            return null;
        }

        try {
            return Integer.parseInt(normalized);
        } catch (NumberFormatException e) {
            throw new UiBadRequestException(fieldName + " 값이 올바르지 않습니다.", e);
        }
    }

    /**
     * 필수 정수 셀을 파싱합니다.
     */
    private static int parseRequiredInteger(final String value, final String fieldName) {
        try {
            return Integer.parseInt(normalizeRequiredText(value, fieldName));
        } catch (NumberFormatException e) {
            throw new UiBadRequestException(fieldName + " 값이 올바르지 않습니다.", e);
        }
    }

    /**
     * 선택 실수 셀을 파싱합니다.
     */
    private static Double parseOptionalDouble(final String value, final String fieldName) {
        final String normalized = normalizeOptionalText(value);
        if (normalized == null) {
            return null;
        }

        try {
            return Double.parseDouble(normalized);
        } catch (NumberFormatException e) {
            throw new UiBadRequestException(fieldName + " 값이 올바르지 않습니다.", e);
        }
    }

    /**
     * 선택 boolean 셀을 파싱합니다(빈값이면 null).
     */
    private static Boolean parseOptionalBoolean(final String value, final String fieldName) {
        final String normalized = normalizeOptionalText(value);
        if (normalized == null) {
            return null;
        }

        return switch (normalized.toLowerCase(Locale.ROOT)) {
            case "true", "1", "y", "yes" -> Boolean.TRUE;
            case "false", "0", "n", "no" -> Boolean.FALSE;
            default -> throw new UiBadRequestException(fieldName + " 값이 올바르지 않습니다.");
        };
    }

    /**
     * 필수 enum 문자열을 파싱합니다.
     */
    private static <T extends Enum<T>> T parseRequiredEnum(
            final String value,
            final Class<T> enumType,
            final String fieldName
    ) {
        final String normalized = normalizeRequiredText(value, fieldName);
        try {
            return Enum.valueOf(enumType, normalized.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new UiBadRequestException(fieldName + " 값이 올바르지 않습니다.", e);
        }
    }

    /**
     * 선택 enum 문자열을 파싱합니다.
     */
    private static <T extends Enum<T>> T parseOptionalEnum(
            final String value,
            final Class<T> enumType,
            final String fieldName
    ) {
        final String normalized = normalizeOptionalText(value);
        if (normalized == null) {
            return null;
        }
        try {
            return Enum.valueOf(enumType, normalized.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new UiBadRequestException(fieldName + " 값이 올바르지 않습니다.", e);
        }
    }

    /**
     * model_version_key + 페이지 계약을 공통 처리하는 유틸리티입니다.
     */
    private <T> List<T> loadAllByModelVersionKey(
            final long modelVersionKey,
            final ModelVersionPageFetcher<T> fetcher
    ) {
        int offset = 0;
        final java.util.ArrayList<T> collected = new java.util.ArrayList<>();

        while (true) {
            final List<T> page = fetcher.fetch(modelVersionKey, PageRequest.of(offset, DETAIL_PAGE_LIMIT));
            if (page == null || page.isEmpty()) {
                break;
            }

            collected.addAll(page);
            if (page.size() < DETAIL_PAGE_LIMIT) {
                break;
            }
            offset += DETAIL_PAGE_LIMIT;
        }

        return List.copyOf(collected);
    }

    /**
     * 업로드 바이트를 엄격한 UTF-8 XML 문자열로 디코딩합니다.
     */
    private static String decodeUtf8Xml(final byte[] xmlBytes) {
        if (xmlBytes == null || xmlBytes.length == 0) {
            throw new UiBadRequestException("업로드할 MDF 파일이 비어 있습니다.");
        }

        try {
            final CharBuffer decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(xmlBytes));
            return stripUtf8Bom(decoded.toString());
        } catch (CharacterCodingException e) {
            throw new UiBadRequestException("MDF 파일은 UTF-8 인코딩이어야 합니다.", e);
        }
    }

    /**
     * XML well-formedness와 외부 엔티티 차단 정책을 함께 검증합니다.
     */
    private void validateXmlWellFormed(
            final String xml,
            final long modelVersionKey,
            final String mdfName
    ) {
        try {
            final DocumentBuilderFactory factory = createSecureDocumentBuilderFactory();
            factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
        } catch (ParserConfigurationException e) {
            log.error("안전한 XML 파서를 초기화할 수 없습니다. modelVersionKey={}, mdfName={}",
                    modelVersionKey, mdfName, e);
            throw new IllegalStateException("안전한 XML 파서를 초기화할 수 없습니다.", e);
        } catch (SAXException | IOException e) {
            log.warn("MDF XML 형식 검증 실패. modelVersionKey={}, mdfName={}", modelVersionKey, mdfName, e);
            throw new UiBadRequestException("MDF XML 형식이 올바르지 않습니다.", e);
        }
    }

    /**
     * XXE 등 외부 엔티티 위험을 차단한 XML 파서를 생성합니다.
     */
    private static DocumentBuilderFactory createSecureDocumentBuilderFactory() throws ParserConfigurationException {
        final DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        return factory;
    }

    /**
     * UTF-8 BOM이 있으면 제거합니다.
     */
    private static String stripUtf8Bom(final String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        if (value.charAt(0) == '\uFEFF') {
            return value.substring(1);
        }
        return value;
    }

    /**
     * 로그 출력용 updatedAt을 null-safe하게 보정합니다.
     */
    private static OffsetDateTime resolveUpdatedAt(final TcModelMdf saved) {
        return saved.updatedAt() == null ? OffsetDateTime.now() : saved.updatedAt();
    }

    /**
     * model_version_key 기반 페이지 조회 함수 시그니처입니다.
     */
    @FunctionalInterface
    private interface ModelVersionPageFetcher<T> {
        List<T> fetch(long modelVersionKey, PageRequest pageRequest);
    }
}
