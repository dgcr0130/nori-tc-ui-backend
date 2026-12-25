package com.nori.tc.ui.adapters.web.controller;

import com.nori.tc.ui.adapters.web.controller.support.UiApiExceptionHandler;
import com.nori.tc.ui.core.exception.UiConflictException;
import com.nori.tc.ui.core.exception.UiNotFoundException;
import com.nori.tc.ui.core.modelchange.ModelChange.Op;
import com.nori.tc.ui.core.modelchange.ModelChangePreview;
import com.nori.tc.ui.core.modelchange.ModelChangePreview.Cell;
import com.nori.tc.ui.core.modelchange.ModelProposal;
import com.nori.tc.ui.core.modelchange.ModelProposal.Status;
import com.nori.tc.ui.core.modelchange.ModelProposalService;
import com.nori.tc.ui.core.modelchange.NewModel;
import com.nori.tc.ui.domain.auth.UserPrincipal;
import com.nori.tc.ui.domain.common.model.UiProtocolType;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 화면과 정한 응답 형식과 오류 상태를 확인합니다. 로그인·CSRF·권한은 starter의 통합 시험이 확인합니다. */
class ModelProposalControllerTest {
    private static final UUID ID = UUID.fromString("3f0c1f4e-6d0b-4c57-9f0e-0f5c0b7f9a11");
    private static final String URL = "/api/model/ai-proposals/" + ID;
    private static final Instant CREATED = Instant.parse("2099-12-25T09:00:00Z");
    private static final UsernamePasswordAuthenticationToken USER =
            new UsernamePasswordAuthenticationToken(new UserPrincipal(7, "kim", Set.of()), null, List.of());
    private final ModelProposalService proposals = mock(ModelProposalService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new ModelProposalController(proposals))
            .setControllerAdvice(new UiApiExceptionHandler(UiControllerTestMessageSource.create())).build();

    @Test
    void pendingProposalHasTheAgreedShape() throws Exception {
        when(proposals.find(ID, 7)).thenReturn(proposal(Status.PENDING, CREATED, null, null, null));
        mvc.perform(get(URL).principal(USER)).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().json("""
                        {"success":true,"data":{"proposalId":"3f0c1f4e-6d0b-4c57-9f0e-0f5c0b7f9a11","kind":"EDIT_MODEL","status":"PENDING",
                         "model":{"name":"DEMO_MODEL","version":"26.07.09.0000","commInterface":"SOCKET","createsEdit":true},
                         "changes":[{"op":"SET","node":"model-parameter","name":"PORTCOUNT","workflowName":null,"type":null,
                                     "cells":[{"column":"value","before":"4","after":"30"}]}],
                         "warnings":["알림"],"createdAt":"2099-12-25T09:00:00Z","expiresAt":"2099-12-26T09:00:00Z",
                         "appliedAt":null,"appliedBy":null,"appliedVersionKey":null,"newModel":null}}""", JsonCompareMode.LENIENT))
                .andExpect(jsonPath("$.data.length()").value(12))
                .andExpect(jsonPath("$.data.changes[0].length()").value(6));
    }

    @Test
    void appliedProposalNamesTheEditVersion() throws Exception {
        when(proposals.apply(ID, 7, "kim")).thenReturn(proposal(Status.APPLIED, CREATED, CREATED.plusSeconds(5), "kim", 42L));
        mvc.perform(post(URL + "/apply").principal(USER)).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.data.status").value("APPLIED")).andExpect(jsonPath("$.data.appliedAt").value("2099-12-25T09:00:05Z"))
                .andExpect(jsonPath("$.data.appliedBy").value("kim")).andExpect(jsonPath("$.data.appliedVersionKey").value(42));
    }

    @Test
    void newModelProposalNamesWhatIsMadeAndWhatIsCopied() throws Exception {
        var proposal = new ModelProposal(ID, "job", "a".repeat(64), ModelProposal.NEW_MODEL, 7, "kim", "NEW_CLN_T01_kim", UiProtocolType.SOCKET, 11L,
                "26.07.09.0000", false, "b".repeat(64), new NewModel("NEW_CLN", true, "T01", null, "DEMO_MAKER_MODEL", "26.07.09.0000"), List.of(), List.of(),
                List.of(), Status.APPLIED, CREATED, CREATED.plusSeconds(86_400), CREATED.plusSeconds(5), "kim", 42L);
        when(proposals.find(ID, 7)).thenReturn(proposal);
        mvc.perform(get(URL).principal(USER)).andExpect(status().isOk()).andExpect(content().json("""
                {"success":true,"data":{"proposalId":"3f0c1f4e-6d0b-4c57-9f0e-0f5c0b7f9a11","kind":"NEW_MODEL","status":"APPLIED",
                 "model":{"name":"NEW_CLN_T01_kim","version":"EDIT","commInterface":"SOCKET","createsEdit":true},"changes":[],"warnings":[],
                 "createdAt":"2099-12-25T09:00:00Z","expiresAt":"2099-12-26T09:00:00Z","appliedAt":"2099-12-25T09:00:05Z","appliedBy":"kim","appliedVersionKey":42,
                 "newModel":{"root":"NEW_CLN","createsRoot":true,"branch":"NEW_CLN_T01_kim","commInterface":"SOCKET","maker":null,
                             "copyFrom":"DEMO_MAKER_MODEL","copyVersion":"26.07.09.0000"}}}""", JsonCompareMode.LENIENT))
                .andExpect(jsonPath("$.data.newModel.length()").value(7));
    }

    @Test
    void pendingProposalPastItsTimeIsExpired() throws Exception {
        when(proposals.find(ID, 7)).thenReturn(proposal(Status.PENDING, Instant.parse("2026-01-01T00:00:00Z"), null, null, null));
        mvc.perform(get(URL).principal(USER)).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("EXPIRED"));
    }

    @Test
    void conflictAndMissingProposalKeepTheScreenErrorShape() throws Exception {
        when(proposals.apply(ID, 7, "kim")).thenThrow(new UiConflictException("모델이 바뀌었습니다."));
        mvc.perform(post(URL + "/apply").principal(USER)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false)).andExpect(jsonPath("$.errorMsg").value("모델이 바뀌었습니다."));
        when(proposals.find(ID, 7)).thenThrow(new UiNotFoundException("변경안을 찾을 수 없습니다."));
        mvc.perform(get(URL).principal(USER)).andExpect(status().isNotFound()).andExpect(jsonPath("$.success").value(false));
    }

    @Test
    void idThatIsNotAUuidIsABadRequest() throws Exception {
        mvc.perform(get("/api/model/ai-proposals/abc").principal(USER)).andExpect(status().isBadRequest());
        verifyNoInteractions(proposals);
    }

    private static ModelProposal proposal(Status status, Instant created, Instant appliedAt, String appliedBy, Long versionKey) {
        return new ModelProposal(ID, "job", "a".repeat(64), ModelProposal.EDIT_MODEL, 7, "kim", "DEMO_MODEL", UiProtocolType.SOCKET, 11L,
                "26.07.09.0000", false, "b".repeat(64), null, List.of(), List.of(new ModelChangePreview(Op.SET, "model-parameter", "PORTCOUNT", null, null,
                        List.of(new Cell("value", "4", "30")))), List.of("알림"), status, created, created.plusSeconds(86_400), appliedAt, appliedBy, versionKey);
    }
}
