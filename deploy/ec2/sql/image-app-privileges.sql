-- V29~V32 적용 뒤 신규 객체 소유자 또는 권한 부여가 가능한 계정으로 실행한다.
-- psql -X -v expected_db=hops -v app_role=hops_spring_app -f image-app-privileges.sql
-- DB 연결 정보와 비밀번호는 서버의 승인된 비밀 주입 방법을 사용한다.
-- 같은 대상에 여러 번 실행할 수 있다. 기존 권한과 기본 권한 정책은 변경하지 않는다.
\set ON_ERROR_STOP on

\if :{?expected_db}
\else
DO $$ BEGIN RAISE EXCEPTION 'expected_db에 적용할 DB명을 지정한다'; END $$;
\endif
\if :{?app_role}
\else
DO $$ BEGIN RAISE EXCEPTION 'app_role에 Spring 실행 계정을 지정한다'; END $$;
\endif

SELECT current_database() = :'expected_db' AS expected_database,
    EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'app_role') AS app_role_exists
\gset
\if :expected_database
\else
DO $$ BEGIN RAISE EXCEPTION '현재 DB와 expected_db가 다르므로 중단한다'; END $$;
\endif
\if :app_role_exists
\else
DO $$ BEGIN RAISE EXCEPTION 'app_role 계정이 존재하지 않으므로 중단한다'; END $$;
\endif

BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

GRANT SELECT, INSERT, UPDATE ON TABLE
    public.image_asset,
    public.inquiry_image_attachment,
    public.image_observation,
    public.image_attachment_disclosure_intent
TO :"app_role";

-- 응답과 변경 이력은 조회·추가에 사용한다.
GRANT SELECT, INSERT ON TABLE
    public.image_observation_response,
    public.image_attachment_problem_link_history,
    public.image_attachment_analysis_history
TO :"app_role";

-- 현재 연결 관계는 DELETE + INSERT로 교체한다.
GRANT SELECT, INSERT, DELETE ON TABLE
    public.image_attachment_problem_link,
    public.image_attachment_analysis_target
TO :"app_role";

-- 결합 뷰의 SELECT ... FOR UPDATE 조회에는 UPDATE 권한도 필요하다.
GRANT SELECT, UPDATE ON TABLE public.inquiry_image_attachment_details TO :"app_role";

GRANT EXECUTE ON FUNCTION public.hops_image_guard_accepted(TEXT) TO :"app_role";
GRANT EXECUTE ON FUNCTION public.hops_image_disclosed(UUID, UUID, INT) TO :"app_role";
GRANT EXECUTE ON FUNCTION public.hops_observation_reply_current(UUID, INT) TO :"app_role";
GRANT EXECUTE ON FUNCTION public.hops_observation_matches(UUID, UUID, INT, UUID, UUID, INT, UUID, TEXT, TEXT, BOOLEAN)
    TO :"app_role";
GRANT EXECUTE ON FUNCTION public.hops_case_image_sources_current(UUID) TO :"app_role";
GRANT EXECUTE ON FUNCTION public.hops_image_automatic_problem(UUID, INT) TO :"app_role";
GRANT EXECUTE ON FUNCTION public.hops_image_staff_visible(UUID, UUID, INT) TO :"app_role";
COMMIT;
