package com.nori.tc.ui.core.modelflow;

/**
 * Model workflow 상세 화면에서 사용하는 JSON 계약 facade 입니다.
 */
public final class ModelDetailWorkflowJsonSupport {

    private ModelDetailWorkflowJsonSupport() {
    }

    public static String buildWorkflowFilterPreview(final String workflowFilter) {
        final String fallback = ModelDetailWorkflowJsonNormalizer.normalizeFirstLine(workflowFilter);
        if (fallback.isEmpty()) {
            return "";
        }

        try {
            final ModelDetailWorkflowJsonParser.WorkflowGroupNode root =
                    ModelDetailWorkflowJsonParser.parseWorkflowFilter(workflowFilter);
            return root == null ? "" : ModelDetailWorkflowJsonSerializer.summarizeWorkflowNode(root);
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    public static String buildActionDataIndexPreview(final String actionDataIndex) {
        final String fallback = ModelDetailWorkflowJsonNormalizer.normalizeFirstLine(actionDataIndex);
        if (fallback.isEmpty()) {
            return "";
        }

        try {
            final ModelDetailWorkflowJsonParser.ParsedActionDataIndex parsed =
                    ModelDetailWorkflowJsonParser.parseActionDataIndex(actionDataIndex);
            if (parsed == null) {
                return "";
            }
            return ModelDetailWorkflowJsonSerializer.summarizeActionDataIndex(parsed);
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    public static void validateWorkflowFilter(final String workflowFilter) {
        ModelDetailWorkflowJsonValidator.validateWorkflowFilter(workflowFilter);
    }

    public static void validateActionDataIndex(final String actionDataIndex) {
        ModelDetailWorkflowJsonValidator.validateActionDataIndex(actionDataIndex);
    }

    /**
     * action_data_index 가 가리키는 MDF 메시지 이름입니다. 가리키지 않으면 null 입니다.
     *
     * @throws IllegalArgumentException 저장할 수 없는 action_data_index 일 때
     */
    public static String mdfTemplateName(final String actionDataIndex) {
        final ModelDetailWorkflowJsonParser.ParsedActionDataIndex parsed =
                ModelDetailWorkflowJsonParser.parseActionDataIndex(actionDataIndex);
        return parsed == null ? null : parsed.mdfTemplateName();
    }
}
