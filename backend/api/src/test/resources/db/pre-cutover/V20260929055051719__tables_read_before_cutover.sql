-- 테스트 전용. 절체 전 스키마로 앱을 띄우는 테스트(PostgresSpringTestBase)는 그 뒤의 migration을 거치지 않는다.
-- 그 뒤에 더해진 표 가운데 이 테스트들이 지나는 코드가 읽는 것만, 읽는 칸만 둔다.
-- V20261224033844470__knw_doc.sql(#536) — 노드를 비활성화할 때 서류철이 붙어 있는지 본다(WorkspaceKnowledge).
create table knw_doc (
    id          uuid        not null primary key,
    wrk_node_id uuid        not null,
    status      varchar(16) not null
);
-- V20261228011801889__knw_mem.sql(#541) — 노드를 비활성화할 때 확정 기억이 붙어 있는지 본다(WorkspaceKnowledge).
create table knw_mem (
    id          uuid        not null primary key,
    wrk_node_id uuid        not null,
    status      varchar(16) not null,
    vld_unt     timestamptz
);
-- V20261228015119590__knw_skl.sql(#540) — 노드를 비활성화할 때 사용 중인 스킬이 붙어 있는지 본다(WorkspaceKnowledge).
create table knw_skl (
    id          uuid        not null primary key,
    wrk_node_id uuid        not null,
    status      varchar(16) not null
);
