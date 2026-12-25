package com.nori.tc.ui.adapters.web.controller;

import com.nori.tc.ui.adapters.web.controller.support.ModelDetailResponseSupport;
import com.nori.tc.ui.adapters.web.dto.request.ModelDetailSaveRequest;
import com.nori.tc.ui.adapters.web.dto.request.ModelDetailSaveRequest.ModelDetailSaveRowItem;
import com.nori.tc.ui.core.port.db.ModelCrudPort;
import com.nori.tc.ui.core.port.db.ModelDetailCommandPort;
import com.nori.tc.ui.core.port.db.ModelDetailCommandPort.DetailRowCommand;
import com.nori.tc.ui.core.port.db.ModelDetailQueryPort;
import com.nori.tc.ui.domain.common.model.UiDcopCollectionRule;
import com.nori.tc.ui.domain.common.model.UiModelStatus;
import com.nori.tc.ui.domain.common.model.UiProtocolType;
import com.nori.tc.ui.domain.model.UiModel;
import com.nori.tc.ui.domain.model.UiModelDcopItem;
import com.nori.tc.ui.domain.model.UiModelMessageFlow;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 화면이 읽은 DCOP 행을 그대로 저장 요청에 실었을 때 저장 포트가 받는 키와 칸을 확인합니다. */
class ModelDetailDcopSaveTest {
    private static final long KEY = 101;
    /** 화면이 새 행에 붙이는 ID의 모양입니다. */
    private static final String NEW_ROW_ID = "detail-mjk2x9a1-4f8z0q";
    private final ModelCrudPort models = mock(ModelCrudPort.class);
    private final ModelDetailQueryPort details = mock(ModelDetailQueryPort.class);
    private final ModelDetailCommandPort commands = mock(ModelDetailCommandPort.class);
    private final ModelDetailController controller = new ModelDetailController(models, details, commands);

    @Test
    void existingRowsKeepTheirKeyAndNewRowsHaveNone() {
        var model = model(UiProtocolType.SECS);
        when(details.findDcopItemsByModelVersionKey(KEY)).thenReturn(List.of(item("EVT_1", "VAR_1")));
        var shown = ModelDetailResponseSupport.buildDetailResponse(details, model, KEY, "dcop-itemes").rows().getFirst();

        save("dcop-itemes", new ModelDetailSaveRowItem(shown.id(), shown.values()),
                new ModelDetailSaveRowItem(NEW_ROW_ID, List.of("NEW", "", "VAR_2", "LAST", "", "2")));

        verify(commands).saveDetailRows(KEY, "dcop-itemes", List.of(
                new DetailRowCommand("12", List.of("ITEM", "EVT_1", "VAR_1", "LAST", "", "3")),
                new DetailRowCommand(null, List.of("NEW", "", "VAR_2", "LAST", "", "2"))));
    }

    @Test
    void socketRowsAreSavedInTheColumnsTheyWereReadFrom() {
        var model = model(UiProtocolType.SOCKET);
        when(details.findDcopItemsByModelVersionKey(KEY)).thenReturn(List.of(item(null, "VAR_1")));
        var shown = ModelDetailResponseSupport.buildDetailResponse(details, model, KEY, "dcop-itemes").rows().getFirst();
        assertEquals(List.of("ITEM", "VAR_1", "LAST", "", "3"), shown.values());

        save("dcop-itemes", new ModelDetailSaveRowItem(shown.id(), shown.values()));

        verify(commands).saveDetailRows(KEY, "dcop-itemes",
                List.of(new DetailRowCommand("12", List.of("ITEM", "", "VAR_1", "LAST", "", "3"))));
    }

    @Test
    void flowRowsKeepTheirKeyToo() {
        var model = model(UiProtocolType.SOCKET);
        when(details.findMessageFlowsByModelVersionKey(KEY)).thenReturn(List.of(
                new UiModelMessageFlow(77, KEY, "WORK", "WO", null, null, null, "ACT", null, null)));
        var shown = ModelDetailResponseSupport.buildDetailResponse(details, model, KEY, "workflow").rows().getFirst();

        save("workflow", new ModelDetailSaveRowItem(shown.id(), shown.values()));

        verify(commands).saveDetailRows(KEY, "workflow",
                List.of(new DetailRowCommand("77", List.of("WORK", "WO", "", "", "", "ACT", ""))));
    }

    private void save(String node, ModelDetailSaveRowItem... rows) {
        assertEquals(HttpStatus.OK, controller.saveDetailRows(KEY, node, new ModelDetailSaveRequest(List.of(rows))).getStatusCode());
    }

    private UiModel model(UiProtocolType protocol) {
        var model = new UiModel(KEY, 1, "MODEL", "ROOT", "EDIT", protocol, UiModelStatus.DEVELOP, null, null, null, null, "kim", "kim");
        when(models.findByModelVersionKey(KEY)).thenReturn(Optional.of(model));
        return model;
    }

    private static UiModelDcopItem item(String eventId, String variableId) {
        return new UiModelDcopItem(12L, KEY, "ITEM", eventId, variableId, UiDcopCollectionRule.LAST, null, 3, null);
    }
}
