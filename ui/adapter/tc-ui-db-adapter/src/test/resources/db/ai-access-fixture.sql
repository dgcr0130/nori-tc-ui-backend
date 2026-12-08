INSERT INTO public.tc_model(model_key, model_name, comm_interface)
VALUES (99000901, 'PHASE3_FIXTURE', 'SECS') ON CONFLICT DO NOTHING;
INSERT INTO public.tc_model_version(model_version_key, model_key, model_version, status)
VALUES (99000901, 99000901, 'A', 'OPERATE'), (99000902, 99000901, 'B', 'OPERATE') ON CONFLICT DO NOTHING;
INSERT INTO public.tc_model_message_flow(message_flow_key, model_version_key, workflow_name, message_name, action_name)
VALUES (99000901, 99000901, '공개 질의 A', '메시지 A', 'Collect'),
       (99000902, 99000901, '공개 질의 B', '메시지 B', 'Collect'),
       (99000903, 99000902, '다른 모델', '메시지 C', 'Collect') ON CONFLICT DO NOTHING;
INSERT INTO public.tc_line(line_key, line_code, line_name)
VALUES (99000901, 'P3_TEST', '독립 검증 라인') ON CONFLICT DO NOTHING;
INSERT INTO public.tc_eqp(eqp_id, line_key, comm_interface, comm_mode, eqp_ip, eqp_port, model_version_key)
VALUES ('P3_TEST_EQP', 99000901, 'SECS', 'ACTIVE', '127.0.0.1', 9000, 99000901)
ON CONFLICT (eqp_id) DO UPDATE SET model_version_key=EXCLUDED.model_version_key;
INSERT INTO public.tc_user_info(user_pk, company, department, user_name, user_id, user_id_norm, password_hash, email, password_changed_at)
VALUES (99000901, '시험', '시험', '열람 사용자', 'p3_reader', 'p3_reader', 'unused', 'p3-reader@example.invalid', clock_timestamp()),
       (99000902, '시험', '시험', '별도 사용자', 'p3_other', 'p3_other', 'unused', 'p3-other@example.invalid', clock_timestamp())
ON CONFLICT (user_pk) DO UPDATE SET status='ACTIVE';
INSERT INTO public.tc_user_group(group_id, group_code, group_name)
VALUES (99000901, 'P3_READERS', '독립 검증 그룹') ON CONFLICT (group_id) DO UPDATE SET is_active=true;
INSERT INTO public.tc_user_group_member(user_pk, group_id)
VALUES (99000901, 99000901), (99000902, 99000901) ON CONFLICT DO NOTHING;
INSERT INTO public.tc_ui_permission(perm_code, perm_name, resource_type, resource)
VALUES ('EQP_READ','설비 읽기','API','/api/eqp'), ('MODEL_READ','모델 읽기','API','/api/model'),
       ('AI_DOC_READ','문서 읽기','API','/api/ai'), ('AI_ADMIN_DOC_READ','관리 문서 읽기','API','/api/ai')
ON CONFLICT (perm_code) DO UPDATE SET is_active=true;
INSERT INTO public.tc_user_group_permission(group_id, perm_id)
SELECT 99000901, perm_id FROM public.tc_ui_permission
WHERE perm_code IN ('EQP_READ','MODEL_READ','AI_DOC_READ','AI_ADMIN_DOC_READ') ON CONFLICT DO NOTHING;
INSERT INTO public.tc_ai_public_scope(user_pk, tool_id, resource_id)
VALUES (99000901, 'tc.model.flows', 'P3_TEST_EQP') ON CONFLICT DO NOTHING;
INSERT INTO public.tc_ai_public_scope(user_pk, tool_id, resource_id, row_id, field_id)
SELECT 99000901, 'tc.model.flows', 'P3_TEST_EQP', 'P3_TEST_EQP:model:99000901:flow:' || flow.id, field.name
FROM (VALUES (99000901), (99000902)) flow(id)
CROSS JOIN (VALUES (''), ('identity.workflowName'), ('identity.messageName')) field(name)
ON CONFLICT DO NOTHING;
