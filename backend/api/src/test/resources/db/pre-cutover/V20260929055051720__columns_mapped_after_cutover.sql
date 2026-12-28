-- 테스트 전용. 절체 전 스키마로 앱을 띄우는 테스트(PostgresSpringTestBase)는 그 뒤의 migration을 거치지 않는다.
-- 그 뒤에 더해져 엔티티에 매핑된 칸이 없으면 스키마 검사(ddl-auto=validate)에 걸려 앱이 뜨지 않으므로 여기서 미리 만든다.
-- V20261223044435048__msg_idm_key_column.sql(#564)
alter table msg add column idm_key text;
-- V20261228003651639__msg_grd_json_column.sql(#544)
alter table msg add column grd_json jsonb;
