package com.nori.tc.ui.core.port.db;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** TC 업무 도구 계약의 유일 정의입니다. 승인·반환값 투영·호스트 계약이 같은 필드 계약을 사용합니다. */
public enum TcAiPublicTool {
    CONNECTION("tc.eqp.getConnectionState", "eqp:string",
            "eqpId:string,observationStatus:string,runtimeState.connectionState:string", "EQP_READ"),
    OPERATIONAL("tc.eqp.getOperationalSnapshot", "eqp:string",
            "activeWorks:strings,lotStatus:string,runtimeState.connectionState:string,runtimeState.eqpState:string", "EQP_READ"),
    REGISTRATION("tc.eqp.readRegistration", "eqp:string", "eqpIp:string,eqpPort:integer", "EQP_READ"),
    MODEL("tc.model.read", "eqp:string",
            "modelName:string,row.mesMsgName:string,row.secsMsgName:string,row.socketMsgName:string", "MODEL_READ"),
    COMM_LOG("tc.commLogs.search", "eqp:string,from:instant,to:instant",
            "direction:string,messageName:string,occurredAt:instant", "COMM_LOG_READ"),
    DLQ("tc.dlq.list", "eqp:string,from:instant,to:instant",
            "entry.occurredAt:instant,entry.reasonCode:string,entry.stage:string,source:string", "DLQ_READ"),
    SELF("tc.auth.myPermissions", "self.v1", "observedAt:instant,permissionCodes:strings"),
    FLOWS("tc.model.flows", "eqp:string", "identity.messageName:string,identity.workflowName:string",
            "EQP_READ", "MODEL_READ"),
    DEMO("tc.demo.scenarios", "eqp:string",
            "association:string,catalogCount:integer,completedCycleCount:integer,createdAt:string,eqpId:string,"
                    + "erroredCycleCount:integer,mode:string,observation:string,runId:string,runState:string,"
                    + "scenarioId:string,targetState:string", "LIVE_MAP_DEMO_RUN_READ");

    private static final Map<String, TcAiPublicTool> BY_ID = Arrays.stream(values())
            .collect(Collectors.toUnmodifiableMap(TcAiPublicTool::id, tool -> tool));

    private final String id;
    private final String input;
    private final String output;
    private final Set<String> permissions;
    private final Set<String> fields;

    TcAiPublicTool(String id, String input, String output, String... permissions) {
        this.id = id;
        this.input = input;
        this.output = output;
        this.permissions = Set.of(permissions);
        this.fields = Arrays.stream(output.split(",")).map(field -> field.substring(0, field.indexOf(':')))
                .collect(Collectors.toUnmodifiableSet());
    }

    public String id() { return id; }
    public String input() { return input; }
    public String output() { return output; }
    public Set<String> permissions() { return permissions; }
    public Set<String> fields() { return fields; }

    public static TcAiPublicTool find(String id) { return BY_ID.get(id); }

    public String resource(String subject, Map<String, Object> arguments) {
        if (this == SELF) return arguments.isEmpty() ? "actor:" + subject : null;
        Object equipment = arguments.get("eqp");
        Set<String> keys = this == COMM_LOG || this == DLQ ? Set.of("eqp", "from", "to") : Set.of("eqp");
        return arguments.keySet().equals(keys) && equipment instanceof String name && !name.isBlank() ? name : null;
    }
}
