-- 전용 격리 DB nori_tc_ai_browser_smoke_test에 V1~V12를 먼저 적용합니다.
-- nori-tc-exec에서 해당 DB의 TC_DB_URL, TC_DB_USER, TC_DB_PASSWORD를 주입합니다.
-- .\gradlew.bat flywayInfo flywayMigrate flywayValidate
-- psql 18 프로세스에 다음 환경 변수를 주입합니다.
-- NORI_TC_AI_BROWSER_FIXTURE_CONFIRM=isolated
-- NORI_TC_AI_BROWSER_READER_BCRYPT 및 NORI_TC_AI_BROWSER_LIMITED_BCRYPT에는
-- 각각 새로 생성한 시험 비밀번호의 BCrypt 해시를 전달합니다.
-- PGHOST, PGPORT, PGUSER 및 비밀번호를 시험 DB 값으로 주입하고, 아래 명령을 실행한 뒤 후보 Pod를 시작합니다.
-- psql -X -d nori_tc_ai_browser_smoke_test -f ui/adapter/tc-ui-db-adapter/src/test/resources/db/ai-browser-smoke-fixture.sql
-- Chromium에는 NORI_TC_AI_BROKER_READER_USER=p3_reader, NORI_TC_AI_BROKER_LIMITED_USER=p3_other와
-- 각 해시에 대응하는 *_PASSWORD를 주입합니다.
-- 보호 권한은 모델 흐름 시험에서 MODEL_READ, 사용자 문서 시험에서 AI_DOC_READ입니다.
\set ON_ERROR_STOP on
\set ECHO none
\set browser_fixture_confirm ''
\getenv browser_fixture_confirm NORI_TC_AI_BROWSER_FIXTURE_CONFIRM

SELECT current_database() = 'nori_tc_ai_browser_smoke_test'
    AND :'browser_fixture_confirm' = 'isolated' AS browser_fixture_allowed
\gset
\if :browser_fixture_allowed
\else
DO $$ BEGIN
    RAISE EXCEPTION '전용 격리 브라우저 시험 DB와 명시적 실행 확인이 필요합니다.';
END $$;
\endif
\unset browser_fixture_confirm

\set browser_reader_bcrypt ''
\set browser_limited_bcrypt ''
\getenv browser_reader_bcrypt NORI_TC_AI_BROWSER_READER_BCRYPT
\getenv browser_limited_bcrypt NORI_TC_AI_BROWSER_LIMITED_BCRYPT

-- 해시는 psql 확장 프로토콜의 바인딩으로 전달해 SQL 문장과 결과에 남기지 않습니다.
SELECT $1::text <> $2::text
    AND $1::text ~ '^[$]2[aby][$](0[4-9]|[12][0-9]|3[01])[$][./0-9A-Za-z]{53}$'
    AND $2::text ~ '^[$]2[aby][$](0[4-9]|[12][0-9]|3[01])[$][./0-9A-Za-z]{53}$' AS browser_bcrypt_valid
\bind :browser_reader_bcrypt :browser_limited_bcrypt
\gset
\if :browser_bcrypt_valid
\else
DO $$ BEGIN
    RAISE EXCEPTION '두 시험 계정에 서로 다른 BCrypt 해시가 필요합니다.';
END $$;
\endif

BEGIN;
SELECT pg_advisory_xact_lock(hashtext('nori.tc.ai.browser-smoke-fixture'));

DO $$ BEGIN
    IF NOT (
        SELECT count(*) = 12 AND count(DISTINCT version) = 12 AND bool_and(success AND type = 'SQL'
            AND version IN ('1','2','3','4','5','6','7','8','9','10','11','12'))
        FROM public.flyway_schema_history
    ) OR NOT EXISTS (
        SELECT 1 FROM public.tc_ai_admission_origin_epoch WHERE singleton AND epoch = 0 AND state = 'CLOSED'
    ) THEN
        RAISE EXCEPTION 'V1~V12 적용과 최초 접수 발급 epoch의 닫힌 상태를 확인해 주세요.';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.tc_user_info
        WHERE (user_pk, user_id, user_id_norm) NOT IN ((99000901, 'p3_reader', 'p3_reader'), (99000902, 'p3_other', 'p3_other'))
    ) OR EXISTS (
        SELECT 1 FROM public.tc_user_group
        WHERE (group_id, group_code) NOT IN (
            (99000901, 'P3_READERS'), (99000902, 'P7_LIMITED'), (99000902, 'P3_BLOCKERS'),
            (99000903, 'VD_T_FLOW_BLOCKERS'))
    ) THEN
        RAISE EXCEPTION '이 fixture 전용 사용자와 그룹만 있는 시험 DB에서 실행해 주세요.';
    END IF;
END $$;

\ir ai-access-fixture.sql

UPDATE public.tc_user_info AS account
SET password_hash = supplied.bcrypt_hash, password_changed_at = clock_timestamp(), updated_at = clock_timestamp()
FROM (VALUES (99000901, $1::text), (99000902, $2::text)) AS supplied(user_pk, bcrypt_hash)
WHERE account.user_pk = supplied.user_pk
\bind :browser_reader_bcrypt :browser_limited_bcrypt
\g
\unset browser_reader_bcrypt
\unset browser_limited_bcrypt

INSERT INTO public.tc_user_group(group_id, group_code, group_name)
VALUES (99000902, 'P7_LIMITED', 'AI 시험 제한 계정')
ON CONFLICT (group_id) DO UPDATE SET is_active = TRUE;

-- 실제 로그인 후 사용자 조회와 설비 화면에 필요한 공통 권한만 두 역할에 연결합니다.
INSERT INTO public.tc_ui_permission(perm_code, perm_name, resource_type, match_type, resource, http_method)
VALUES ('AUTH_ME_PERM', '내 정보 읽기', 'API', 'EXACT', '/api/auth/me', 'GET'),
       ('AUTH_LOGOUT_PERM', '로그아웃', 'API', 'EXACT', '/api/auth/logout', 'POST'),
       ('EQP_READ', '설비 읽기', 'API', 'PREFIX', '/api/eqp', 'GET'),
       ('LINE_READ', '라인 읽기', 'API', 'EXACT', '/api/line', 'GET'),
       ('MODEL_READ', '모델 읽기', 'API', 'PREFIX', '/api/model', 'GET')
ON CONFLICT (perm_code) DO UPDATE SET resource_type = EXCLUDED.resource_type, match_type = EXCLUDED.match_type,
    resource = EXCLUDED.resource, http_method = EXCLUDED.http_method, is_active = TRUE;

-- Phase 3의 공유 권한을 정리하고 모델·사용자 문서 권한을 READER 한 계정에 결속합니다.
DELETE FROM public.tc_user_group_member WHERE group_id IN (99000901, 99000902);
DELETE FROM public.tc_user_group_permission WHERE group_id IN (99000901, 99000902);

INSERT INTO public.tc_user_group_member(user_pk, group_id)
VALUES (99000901, 99000901), (99000902, 99000902);

INSERT INTO public.tc_user_group_permission(group_id, perm_id)
SELECT fixture_group.group_id, permission.perm_id
FROM (VALUES (99000901), (99000902)) AS fixture_group(group_id)
JOIN public.tc_ui_permission AS permission
  ON permission.perm_code IN ('AUTH_ME_PERM', 'AUTH_LOGOUT_PERM', 'EQP_READ', 'LINE_READ')
  OR (fixture_group.group_id = 99000901 AND permission.perm_code IN ('MODEL_READ', 'AI_DOC_READ'));

-- 모델 판본 99000901의 두 Flow에서 필드별 철회와 독립 필드 유지를 구분할 수 있게 합니다.
UPDATE public.tc_model_message_flow AS flow
SET message_name = sample.message_name, workflow_name = sample.workflow_name
FROM (VALUES (99000901, 'VD_T_FLOW_A_MESSAGE', 'VD_T_FLOW_A_WORKFLOW'),
             (99000902, 'VD_T_FLOW_B_MESSAGE', 'VD_T_FLOW_B_WORKFLOW'))
     AS sample(message_flow_key, message_name, workflow_name)
WHERE flow.model_version_key = 99000901 AND flow.message_flow_key = sample.message_flow_key;

-- p3_reader의 기존 읽기 권한을 유지한 채, 두 번째 활성 그룹에서만 두 필드를 번갈아 차단합니다.
INSERT INTO public.tc_user_group(group_id, group_code, group_name)
VALUES (99000903, 'VD_T_FLOW_BLOCKERS', 'AI 시험 Flow 필드 차단 그룹')
ON CONFLICT (group_id) DO UPDATE SET is_active = TRUE;

INSERT INTO public.tc_user_group_member(user_pk, group_id)
VALUES (99000901, 99000903)
ON CONFLICT (user_pk, group_id) DO NOTHING;

COMMIT;
