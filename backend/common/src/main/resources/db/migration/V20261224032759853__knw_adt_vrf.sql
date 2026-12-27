-- 04·DATA: 지식 변경 기록(#543)의 검사 결과. KnowledgeAuditVerifier가 쓰고 지식 감사 화면(#546)이 읽는다.
-- 기존 데이터 전제: 없다(새 테이블).
-- 이관·중단 조건: 없다.

-- 회사마다 마지막 검사 한 행. 감사 기록이 아니라 검사할 때마다 덮어쓴다(지난 어긋남은 서버 로그에 있다).
-- 사슬 끝 표(knw_adt_tail)에 칸으로 두지 않는다 — 검사가 기록 쓰기의 잠금과 겹친다. tnn FK도 그 표와 같은 이유로 두지 않는다.
create table knw_adt_vrf (
    tnn_id   uuid        not null,
    -- 검사를 시작한 시각. 그 뒤에 남은 기록은 다음 검사가 본다.
    chc_at   timestamptz not null,
    -- 이 순번까지 봤다.
    last_seq bigint      not null,
    -- 어긋난 곳의 수. 0이면 정상이다.
    err_cnt  bigint      not null,
    -- 앞에서부터 100곳까지. 예: [{"seq": 3, "kind": "RECORD_CHANGED"}]. kind는 KnowledgeAuditVerifier.Fault다.
    err_json jsonb       not null,
    primary key (tnn_id)
);
