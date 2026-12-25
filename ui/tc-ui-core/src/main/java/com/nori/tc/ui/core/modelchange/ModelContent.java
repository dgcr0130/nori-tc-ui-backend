package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.core.modelflow.ModelDetailWorkflowJsonSupport;
import com.nori.tc.ui.core.port.db.ModelDetailQueryPort;
import com.nori.tc.ui.domain.model.UiModelDcopItem;
import com.nori.tc.ui.domain.model.UiModelEventId;
import com.nori.tc.ui.domain.model.UiModelMdf;
import com.nori.tc.ui.domain.model.UiModelMesMessage;
import com.nori.tc.ui.domain.model.UiModelMessageFlow;
import com.nori.tc.ui.domain.model.UiModelParam;
import com.nori.tc.ui.domain.model.UiModelPlcGroup;
import com.nori.tc.ui.domain.model.UiModelPlcRegister;
import com.nori.tc.ui.domain.model.UiModelReportId;
import com.nori.tc.ui.domain.model.UiModelSecsMessage;
import com.nori.tc.ui.domain.model.UiModelSocketMessage;
import com.nori.tc.ui.domain.model.UiModelVariableId;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** 모델 버전 하나의 상세 12개 종류 전체입니다. 행의 순서는 화면과 같습니다. */
public record ModelContent(List<UiModelParam> parameters, List<UiModelSecsMessage> secsMessages,
                           List<UiModelSocketMessage> socketMessages, List<UiModelMesMessage> mesMessages,
                           List<UiModelVariableId> variables, List<UiModelReportId> reports, List<UiModelEventId> events,
                           List<UiModelMessageFlow> flows, Map<Long, List<String>> flowDcopNames,
                           List<UiModelMdf> mdfs, List<UiModelDcopItem> dcopItems,
                           List<UiModelPlcGroup> plcGroups, List<UiModelPlcRegister> plcRegisters) {
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * MDF 파일을 업무 서버의 규칙으로 읽은 결과입니다.
     *
     * @param document 읽지 못했으면 null입니다.
     * @param problem 읽지 못한 이유이며, 읽었으면 null입니다.
     */
    public record Mdf(String name, MdfDocument document, String problem) {}

    static ModelContent load(final ModelDetailQueryPort details, final long versionKey) {
        return new ModelContent(details.findParamsByModelVersionKey(versionKey),
                details.findSecsMessagesByModelVersionKey(versionKey),
                details.findSocketMessagesByModelVersionKey(versionKey),
                details.findMesMessagesByModelVersionKey(versionKey),
                details.findVariableIdsByModelVersionKey(versionKey),
                details.findReportIdsByModelVersionKey(versionKey),
                details.findEventIdsByModelVersionKey(versionKey),
                details.findMessageFlowsByModelVersionKey(versionKey),
                details.findFlowDcopItemNamesByModelVersionKey(versionKey),
                details.findMdfByModelVersionKey(versionKey).stream().toList(),
                details.findDcopItemsByModelVersionKey(versionKey),
                details.findPlcGroupsByModelVersionKey(versionKey),
                details.findPlcRegistersByModelVersionKey(versionKey));
    }

    /** MDF 파일이 없으면 비어 있습니다. */
    public Optional<Mdf> mdf() {
        return mdfs.stream().findFirst().map(file -> {
            try {
                return new Mdf(file.mdfName(), MdfDocument.read(file.mdfFile()), null);
            } catch (IllegalArgumentException unreadable) {
                return new Mdf(file.mdfName(), null, unreadable.getMessage());
            }
        });
    }

    /** 쉼표로 이은 ID 목록을 나눕니다. Report의 변수와 Event의 Report를 이렇게 적습니다. */
    public static List<String> ids(final String joined) {
        return joined == null ? List.of()
                : Arrays.stream(joined.split(",")).map(String::trim).filter(id -> !id.isEmpty()).toList();
    }

    /** 이미 저장된 Flow가 가리키는 MDF 메시지 이름입니다. 가리키지 않거나 dataIndex를 읽지 못하면 null입니다. */
    public static String mdfTemplateName(final String storedDataIndex) {
        try {
            return ModelDetailWorkflowJsonSupport.mdfTemplateName(storedDataIndex);
        } catch (IllegalArgumentException | JacksonException unreadable) {
            return null;
        }
    }

    /** 종류의 행 수입니다. mdf는 파일 수입니다. */
    public int count(final String node) {
        return switch (node) {
            case "model-parameter" -> parameters.size();
            case "secs-message" -> secsMessages.size();
            case "socket-message" -> socketMessages.size();
            case "mes-message" -> mesMessages.size();
            case "variableides" -> variables.size();
            case "reportides" -> reports.size();
            case "eventides" -> events.size();
            case "workflow" -> flows.size();
            case "mdf" -> mdfs.size();
            case "dcop-itemes" -> dcopItems.size();
            case "plc-group" -> plcGroups.size();
            case "plc-register" -> plcRegisters.size();
            default -> throw new IllegalArgumentException("알 수 없는 모델 상세 종류입니다. node=" + node);
        };
    }

    /** 키·수정 시각·행 순서와 관계없이 내용이 같으면 같은 값입니다. 체크아웃한 편집본은 원본과 같습니다. */
    String digest() {
        var kinds = new LinkedHashMap<String, List<String>>();
        kinds.put("model-parameter", rows(parameters, row -> cells(row.paramName(), row.paramValue(), row.description())));
        kinds.put("secs-message", rows(secsMessages, row -> cells(row.secsMsgName(), row.description())));
        kinds.put("socket-message", rows(socketMessages, row -> cells(row.socketMsgName(), row.description())));
        kinds.put("mes-message", rows(mesMessages, row -> cells(row.mesMsgName(), row.description())));
        kinds.put("variableides", rows(variables, row -> cells(row.variableId(), row.variableIdType(), row.description())));
        kinds.put("reportides", rows(reports, row -> cells(row.reportId(), row.variableId(), row.enabled(), row.description())));
        kinds.put("eventides", rows(events, row -> cells(row.eventId(), row.reportId(), row.enabled(), row.description())));
        kinds.put("workflow", rows(flows, row -> cells(row.workflowName(), row.messageName(), row.eventId(), row.transactionId(),
                row.workflowFilter(), row.actionName(), row.actionDataIndex(),
                flowDcopNames.getOrDefault(row.messageFlowKey(), List.of()).stream().sorted().toList())));
        kinds.put("mdf", rows(mdfs, row -> cells(row.mdfName(), sha256(row.mdfFile()))));
        kinds.put("dcop-itemes", rows(dcopItems, row -> cells(row.dcopItemName(), row.eventId(), row.variableId(),
                row.collectionRule(), row.calculationRule(), row.orderRule())));
        kinds.put("plc-group", rows(plcGroups, row -> cells(row.messageName(), row.area(), row.startAddress(), row.readCount(),
                row.pollPeriodMs(), row.addressQualifier(), row.description())));
        kinds.put("plc-register", rows(plcRegisters, row -> cells(row.groupMessageName(), row.wordOffset(), row.variableName(),
                row.dataType(), row.length(), row.bitIndex(), row.byteIndex(), row.byteOrder(), row.wordOrder(), row.scale(),
                row.bcdSigned(), row.charEncoding(), row.description())));
        return sha256(JSON.writeValueAsString(kinds));
    }

    static String sha256(final String text) {
        return sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256을 쓸 수 없습니다.", impossible);
        }
    }

    private static <T> List<String> rows(final List<T> source, final Function<T, List<Object>> cells) {
        return source.stream().map(row -> JSON.writeValueAsString(cells.apply(row))).sorted().toList();
    }

    private static List<Object> cells(final Object... values) {
        return new ArrayList<>(Arrays.asList(values));
    }
}
