package com.nori.tc.ui.core.port.db;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SequencedSet;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** TC 업무 도구 계약의 유일 정의입니다. 승인·반환값 투영·호스트 계약이 같은 필드 계약을 사용합니다. */
public enum TcAiPublicTool {
    CONNECTION("tc.eqp.getConnectionState", ResourceKind.EQUIPMENT, "eqp:string",
            "eqpId:string,observationStatus:string,runtimeState.connectionState:string",
            Set.of(), null, "EQP_READ"),
    OPERATIONAL("tc.eqp.getOperationalSnapshot", ResourceKind.EQUIPMENT, "eqp:string",
            "activeWorks:strings,currentLot.carrierId:string,currentLot.lotId:string,lotStatus:string,"
                    + "runtimeState.connectionState:string,runtimeState.controlState:string,"
                    + "runtimeState.desiredState:string,runtimeState.eqpState:string",
            Set.of(), null, "EQP_READ"),
    REGISTRATION("tc.eqp.readRegistration", ResourceKind.EQUIPMENT, "eqp:string",
            "appliedParamVersion:string,businessJar.jarFileName:string,commInterface:string,commMode:string,"
                    + "enabled:boolean,eqpIp:string,eqpPort:integer,gatewayJar.jarFileName:string,"
                    + "hsms.deviceId:integer,hsms.linkTestEnabled:boolean,hsms.linkTestInterval:integer,"
                    + "hsms.maxMsgBytes:integer,hsms.t3Timeout:integer,hsms.t5Timeout:integer,hsms.t6Timeout:integer,"
                    + "hsms.t7Timeout:integer,hsms.t8Timeout:integer,isDev:boolean,line.lineCode:string,"
                    + "line.lineName:string,logPolicy.logLevel:string,logPolicy.logPath:string,"
                    + "logPolicy.logRetentionDays:integer,model.modelName:string,model.modelVersion:string,"
                    + "model.status:string,plc.enabledPollGroups:strings,plc.plcProtocol:string,"
                    + "plc.pollTimeoutMs:integer,plc.reconnectMaxRetries:integer,plc.transport:string,"
                    + "plc.unitId:integer,routePartition:integer,socket.charset:string,"
                    + "socket.heartbeatEnabled:boolean,socket.heartbeatInterval:integer,"
                    + "socket.keepAliveEnabled:boolean,socket.maxFrameSizeBytes:integer,socket.readTimeout:integer,"
                    + "socket.socketProtocolType:string,socket.writeTimeout:integer",
            Set.of(), null, "EQP_READ"),
    MODEL("tc.model.read", ResourceKind.MODEL_BOUND, "eqp:string",
            "maker:string,modelName:string,modelVersion:string,row.mesMsgName:string,row.paramName:string,"
                    + "row.paramValue:string,row.secsMsgName:string,row.socketMsgName:string,status:string",
            Set.of("row.paramValue"), null, "MODEL_READ"),
    COMM_LOG("tc.commLogs.search", ResourceKind.EQUIPMENT, "eqp:string,from:instant,to:instant",
            "direction:string,messageName:string,occurredAt:instant,payload:string,source:string,"
                    + "total.count:integer,total.firstAt:instant,total.lastAt:instant",
            Set.of("payload"), "occurredAt", "COMM_LOG_READ"),
    DLQ("tc.dlq.list", ResourceKind.EQUIPMENT, "eqp:string,from:instant,to:instant",
            "entry.messageName:string,entry.occurredAt:instant,entry.reasonCode:string,entry.reasonMessage:string,"
                    + "entry.stage:string,entry.traceId:string,source:string,"
                    + "total.count:integer,total.firstAt:instant,total.lastAt:instant",
            Set.of("entry.reasonMessage"), "entry.occurredAt", "DLQ_READ"),
    SELF("tc.auth.myPermissions", ResourceKind.ACTOR, "self.v1", "observedAt:instant,permissionCodes:strings",
            Set.of(), null),
    FLOWS("tc.model.flows", ResourceKind.MODEL_BOUND, "eqp:string",
            "identity.messageName:string,identity.workflowName:string",
            Set.of(), null, "EQP_READ", "MODEL_READ"),
    DEMO("tc.demo.scenarios", ResourceKind.EQUIPMENT, "eqp:string",
            "association:string,catalogCount:integer,completedCycleCount:integer,createdAt:string,eqpId:string,"
                    + "erroredCycleCount:integer,mode:string,observation:string,runId:string,runState:string,"
                    + "scenarioId:string,targetState:string",
            Set.of(), null, "LIVE_MAP_DEMO_RUN_READ"),
    PARAMETERS("tc.eqp.readParameters", ResourceKind.EQUIPMENT, "eqp:string",
            "currentlyApplied:boolean,description:string,paramName:string,paramValue:string,paramVersion:string,"
                    + "updatedAt:instant",
            Set.of("description", "paramValue"), null, "EQP_READ"),
    PORTS("tc.eqp.readPorts", ResourceKind.EQUIPMENT, "eqp:string",
            "carrierId:string,carrierState:string,carrierType:string,portId:string,portState:string,"
                    + "portType:string,updatedAt:instant",
            Set.of(), null, "EQP_READ"),
    OVERVIEW("tc.eqp.overview", ResourceKind.LINE_SCOPE, "scope:string",
            "byConnection.count:integer,byConnection.eqpIds:strings,byConnection.state:string,"
                    + "byEqpState.count:integer,byEqpState.eqpIds:strings,byEqpState.state:string,"
                    + "byInterface.count:integer,byInterface.eqpIds:strings,byInterface.state:string,"
                    + "byUse.count:integer,byUse.eqpIds:strings,byUse.state:string,"
                    + "total.count:integer,total.lineCodes:strings",
            Set.of(), null, "EQP_READ"),
    DEPLOYS("tc.deploys.history", ResourceKind.EQUIPMENT_SCOPE, "scope:string,from:instant,to:instant",
            "businessJarName:string,createdAt:instant,deployKey:integer,deployName:string,deployStatus:string,"
                    + "finishedAt:instant,modelName:string,modelVersion:string,startedAt:instant,target.eqpId:string,"
                    + "target.errorCode:string,target.errorMessage:string,target.status:string,"
                    + "targets.completed:integer,targets.failed:integer,targets.total:integer",
            Set.of("target.errorMessage"), "createdAt", "DEPLOY_READ"),
    QUARANTINE("tc.eqp.quarantine", ResourceKind.EQUIPMENT_SCOPE, "scope:string",
            "eqpId:string,quarantinedAt:instant,reasonCode:string,reasonMessage:string",
            Set.of("reasonMessage"), "quarantinedAt", "DLQ_READ"),
    REPAIR_TASKS("tc.eqp.repairTasks", ResourceKind.EQUIPMENT_SCOPE, "scope:string",
            "commandType:string,createdAt:instant,eqpId:string,errorCode:string,errorMessage:string,"
                    + "repairAction:string,taskId:string",
            Set.of("errorMessage"), "createdAt", "DLQ_READ"),
    LOG_ERRORS("tc.logs.errors", ResourceKind.SERVICE, "service:string,from:instant,to:instant",
            Outputs.COUNTED_LOG, Set.of("message"), "occurredAt", "AI_LOG_READ"),
    LOG_SERVICE("tc.logs.service", ResourceKind.SERVICE, "service:string,from:instant,to:instant",
            Outputs.LOG, Set.of("message"), "occurredAt", "AI_LOG_READ"),
    LOG_EQUIPMENT("tc.logs.equipment", ResourceKind.EQUIPMENT, "eqp:string,from:instant,to:instant",
            Outputs.LOG, Set.of("message"), "occurredAt", "AI_LOG_READ", "EQP_READ"),
    LOG_SEARCH_ERRORS("tc.logs.searchErrors", ResourceKind.SERVICE, "service:string,text:string,from:instant,to:instant",
            Outputs.COUNTED_LOG, Set.of("message"), "occurredAt", "AI_LOG_READ"),
    LOG_SEARCH_SERVICE("tc.logs.searchService", ResourceKind.SERVICE, "service:string,text:string,from:instant,to:instant",
            Outputs.COUNTED_LOG, Set.of("message"), "occurredAt", "AI_LOG_READ"),
    LOG_SEARCH_EQUIPMENT("tc.logs.searchEquipment", ResourceKind.EQUIPMENT, "eqp:string,text:string,from:instant,to:instant",
            Outputs.COUNTED_LOG, Set.of("message"), "occurredAt", "AI_LOG_READ", "EQP_READ"),
    TRACE_READ("tc.traces.read", ResourceKind.TRACE, "trace:string",
            "durationMs:integer,errorMessage:string,operation:string,parentSpanId:string,service:string,"
                    + "spanId:string,startedAt:instant,status:string",
            Set.of("errorMessage"), "startedAt", "AI_TRACE_READ"),
    TRACE_SEARCH("tc.traces.search", ResourceKind.SERVICE, "service:string,from:instant,to:instant",
            "durationMs:integer,operation:string,service:string,startedAt:instant,status:string,traceId:string",
            Set.of(), "startedAt", "AI_TRACE_READ"),
    CODE_SEARCH("tc.code.search", ResourceKind.SYMBOL, "symbol:string",
            "commit:string,endLine:integer,path:string,repository:string,snippet:string,startLine:integer",
            Set.of("snippet"), null, "AI_CODE_READ"),
    CODE_READ("tc.code.read", ResourceKind.FILE, "file:string",
            "commit:string,endLine:integer,path:string,repository:string,snippet:string,startLine:integer,"
                    + "totalLines:integer",
            Set.of("snippet"), null, "AI_CODE_READ"),
    MODEL_CHANGE_CONTEXT("tc.model.changeContext", ResourceKind.MODEL_NAME, "model:string,focus:string",
            "count.node:string,count.rows:integer,dcop.calculationRule:string,dcop.collectionRule:string,"
                    + "dcop.eventId:string,dcop.name:string,dcop.orderRule:integer,dcop.variableId:string,"
                    + "flow.actionDataIndex:string,flow.actionName:string,flow.dcopItems:strings,flow.eventId:string,"
                    + "flow.messageName:string,flow.transactionId:string,flow.workflowFilter:string,flow.workflowName:string,"
                    + "mdf.fields:string,mdf.name:string,mdf.output:string,mdf.target:string,mdf.template:string,"
                    + "mdfFile.messageCount:integer,mdfFile.name:string,mdfFile.problem:string,model.commInterface:string,"
                    + "model.editOwner:string,model.editState:string,model.equipmentCount:integer,model.matchedBy:string,"
                    + "model.name:string,model.parent:string,model.status:string,model.version:string,"
                    + "plcGroup.addressQualifier:string,plcGroup.area:string,plcGroup.description:string,plcGroup.name:string,"
                    + "plcGroup.pollPeriodMs:integer,plcGroup.readCount:integer,plcGroup.startAddress:integer,"
                    + "plcRegister.bcdSigned:boolean,plcRegister.bitIndex:integer,plcRegister.byteIndex:integer,"
                    + "plcRegister.byteOrder:string,plcRegister.charEncoding:string,plcRegister.dataType:string,"
                    + "plcRegister.description:string,plcRegister.groupName:string,plcRegister.length:integer,"
                    + "plcRegister.name:string,plcRegister.scale:string,plcRegister.wordOffset:integer,"
                    + "plcRegister.wordOrder:string,row.description:string,row.enabled:boolean,row.name:string,row.node:string,"
                    + "row.type:string,row.value:string",
            Set.of("dcop.calculationRule", "flow.actionDataIndex", "flow.workflowFilter", "mdf.fields", "mdf.template", "mdfFile.problem",
                    "plcGroup.description", "plcRegister.description", "row.description", "row.value"), null, "MODEL_READ", "MODEL_WRITE"),
    MODEL_PROPOSE_CHANGE("tc.model.proposeChange", ResourceKind.MODEL_NAME, "model:string,changes:string",
            "changeCount:integer,expiresAt:instant,problems:strings,proposalId:string,status:string,warnings:strings",
            Set.of(), null, "MODEL_READ", "MODEL_WRITE"),
    MODEL_PROPOSE_NEW("tc.model.proposeNew", ResourceKind.NEW_MODEL_NAME, "model:string,spec:string",
            "changeCount:integer,expiresAt:instant,modelName:string,problems:strings,proposalId:string,status:string,warnings:strings",
            Set.of(), null, "MODEL_READ", "MODEL_WRITE");

    /** 전체 범위를 뜻하는 자원 값입니다. 대소문자까지 같아야 합니다. */
    public static final String ALL = "ALL";

    /** 로그·추적을 읽을 수 있는 서비스의 유일한 허용 목록입니다. */
    public static final SequencedSet<String> SERVICES = Collections.unmodifiableSequencedSet(new LinkedHashSet<>(List.of(
            "tc-gateway", "tc-business", "tc-ui-backend", "tc-ui-front", "tc-simulator")));

    /**
     * 첫 입력 인자가 가리키는 권한 판정 자원의 종류입니다.
     * 형식과 허용 목록은 여기서만 정하고, 저장소에 있는 값인지는 판정 저장소가 확인합니다.
     * MODEL_BOUND는 설비 ID이거나, 그 이름의 설비가 없으면 모델 이름입니다.
     */
    public enum ResourceKind {
        ACTOR, EQUIPMENT, MODEL_BOUND, LINE_SCOPE, EQUIPMENT_SCOPE, SERVICE, TRACE, SYMBOL, FILE, MODEL_NAME, NEW_MODEL_NAME;

        private static final int MAX_NAME_LENGTH = 64;
        private static final int MAX_MODEL_NAME_LENGTH = 256;
        private static final Pattern TRACE_ID = Pattern.compile("[0-9a-f]{16,32}");
        private static final Pattern SYMBOL_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.$-]{2,127}");

        /** 저장소 조회 없이 판단할 수 있는 형식입니다. */
        public boolean wellFormed(String resource) {
            return switch (this) {
                case SERVICE -> resource.equals(ALL) || SERVICES.contains(resource);
                case TRACE -> TRACE_ID.matcher(resource).matches();
                case SYMBOL -> SYMBOL_NAME.matcher(resource).matches();
                case FILE -> FileTarget.parse(resource) != null;
                case MODEL_NAME, NEW_MODEL_NAME -> !resource.isBlank() && resource.strip().equals(resource)
                        && resource.codePointCount(0, resource.length()) <= MAX_MODEL_NAME_LENGTH
                        && resource.codePoints().noneMatch(Character::isISOControl);
                case ACTOR -> !resource.isBlank();
                case MODEL_BOUND -> !resource.isBlank() && resource.codePointCount(0, resource.length()) <= MAX_MODEL_NAME_LENGTH;
                case EQUIPMENT, LINE_SCOPE, EQUIPMENT_SCOPE -> !resource.isBlank()
                        && resource.codePointCount(0, resource.length()) <= MAX_NAME_LENGTH;
            };
        }
    }

    /**
     * FILE 자원 값 {@code [저장소:]파일[#L시작[-L끝]]}을 나눈 것입니다. 저장소나 줄을 말하지 않았으면 null입니다.
     *
     * @param path 저장소 기준 전체 경로이거나 경로의 뒷부분
     * @param startLine 1부터이며, 끝 줄을 포함합니다. int보다 큰 수는 int의 최댓값입니다.
     */
    public record FileTarget(String repository, String path, Integer startLine, Integer endLine) {
        private static final int MAX_LENGTH = 256;
        private static final Pattern FORMAT = Pattern.compile("(?:([A-Za-z0-9._-]{1,100}):)?([A-Za-z0-9_.$/-]+)"
                + "(?:#L([1-9][0-9]*)(?:-L([1-9][0-9]*))?)?");
        private static final BigInteger MAX_LINE = BigInteger.valueOf(Integer.MAX_VALUE);

        /** 형식이 틀리면 null입니다. */
        private static FileTarget parse(String resource) {
            var parts = FORMAT.matcher(resource);
            if (resource.length() > MAX_LENGTH || !parts.matches()
                    || Arrays.stream(parts.group(2).split("/", -1)).anyMatch(part -> part.isEmpty() || part.equals(".."))) return null;
            if (parts.group(3) == null) return new FileTarget(parts.group(1), parts.group(2), null, null);
            var start = new BigInteger(parts.group(3));
            var end = parts.group(4) == null ? start : new BigInteger(parts.group(4));
            return end.compareTo(start) < 0 ? null
                    : new FileTarget(parts.group(1), parts.group(2), start.min(MAX_LINE).intValue(), end.min(MAX_LINE).intValue());
        }
    }

    /** 계약 문자열의 필드 자료형입니다. */
    public enum FieldType { STRING, STRINGS, INTEGER, BOOLEAN, INSTANT }

    private static final class Outputs {
        private static final String LOG = "eventCode:string,exceptionType:string,level:string,logger:string,"
                + "message:string,occurredAt:instant,service:string,traceId:string";
        private static final String COUNTED_LOG = "eventCode:string,exceptionType:string,level:string,logger:string,"
                + "message:string,occurredAt:instant,service:string,"
                + "total.count:integer,total.firstAt:instant,total.lastAt:instant,traceId:string";
    }

    private static final Map<String, TcAiPublicTool> BY_ID = Arrays.stream(values())
            .collect(Collectors.toUnmodifiableMap(TcAiPublicTool::id, tool -> tool));

    private final String id;
    private final ResourceKind resourceKind;
    private final String input;
    private final String output;
    private final Set<String> permissions;
    private final List<String> arguments;
    private final Map<String, FieldType> fieldTypes;
    private final Set<String> textFields;
    private final String timeField;

    TcAiPublicTool(String id, ResourceKind resourceKind, String input, String output, Set<String> textFields,
                   String timeField, String... permissions) {
        this.id = id;
        this.resourceKind = resourceKind;
        this.input = input;
        this.output = output;
        this.permissions = Set.of(permissions);
        this.arguments = resourceKind == ResourceKind.ACTOR ? List.of()
                : Arrays.stream(input.split(",")).map(argument -> argument.substring(0, argument.indexOf(':'))).toList();
        var types = new LinkedHashMap<String, FieldType>();
        for (String field : output.split(",")) {
            int separator = field.indexOf(':');
            types.put(field.substring(0, separator),
                    FieldType.valueOf(field.substring(separator + 1).toUpperCase(Locale.ROOT)));
        }
        this.fieldTypes = Collections.unmodifiableMap(types);
        this.textFields = Set.copyOf(textFields);
        this.timeField = timeField;
    }

    public String id() { return id; }
    public ResourceKind resourceKind() { return resourceKind; }
    public String input() { return input; }
    public String output() { return output; }
    public Set<String> permissions() { return permissions; }
    public Set<String> fields() { return fieldTypes.keySet(); }
    public FieldType fieldType(String field) { return fieldTypes.get(field); }

    /** 버리지 않고 비밀·개인정보만 가려 돌려주는 긴 글 필드입니다. */
    public Set<String> textFields() { return textFields; }

    /** 항목의 대표 시각을 담는 필드이며, 시각 자료가 아니면 null입니다. */
    public String timeField() { return timeField; }

    public static TcAiPublicTool find(String id) { return BY_ID.get(id); }

    /** SERVICE 자원 값을 실제 서비스 이름으로 풉니다. */
    public static SequencedSet<String> services(String resource) {
        if (!ResourceKind.SERVICE.wellFormed(resource)) throw new IllegalArgumentException("허용하지 않은 서비스입니다.");
        return resource.equals(ALL) ? SERVICES : Collections.unmodifiableSequencedSet(new LinkedHashSet<>(List.of(resource)));
    }

    /** FILE 자원 값을 저장소·경로·줄로 나눕니다. */
    public static FileTarget file(String resource) {
        var target = FileTarget.parse(resource);
        if (target == null) throw new IllegalArgumentException("파일 형식이 올바르지 않습니다.");
        return target;
    }

    /** 인자 이름이 계약 입력과 정확히 같고 첫 인자가 자원 형식에 맞을 때만 자원 값을 돌려주며, 아니면 null입니다. */
    public String resource(String subject, Map<String, Object> values) {
        if (!values.keySet().equals(Set.copyOf(arguments))) return null;
        if (arguments.isEmpty()) return "actor:" + subject;
        return values.get(arguments.getFirst()) instanceof String name && resourceKind.wellFormed(name) ? name : null;
    }
}
