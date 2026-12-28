-- 04·DATA
-- 변경 이유: 지식 감사 화면(#546)이 지식 변경 기록(knw_adt)을 대상 · 사람 · 시각으로 찾고, [확인함]이 어느 기록을 봤는지 찾는다.
--   [확인함]은 새 동작 REVIEWED이고, aft_json의 reviewedSeq에 본 기록의 순번을 적는다. 동작 이름은 제약으로 묶지 않아 CHECK는 그대로다.
-- 기존 데이터 전제: 없다. 색인만 더하고 기록 · 트리거 · 해시 사슬은 건드리지 않는다.
-- 이관·중단 조건: 데이터 변경 없음. 색인을 만드는 동안 이 표의 쓰기(지식 변경)가 기다린다. 표를 쓰는 중이면 최대 10초 기다리고 실패한다.
--   되돌릴 때는 색인 넷만 지운다. 이전 버전 앱은 이 색인이 있어도 그대로 돈다.

set local lock_timeout = '10s';

create index ix_knw_adt_target on knw_adt (tnn_id, trg_id, seq);
create index ix_knw_adt_actor on knw_adt (tnn_id, act_user_id, seq);
create index ix_knw_adt_created on knw_adt (tnn_id, created_at);
-- 조회(KnowledgeAuditService)가 같은 식과 같은 조건을 써야 이 색인을 탄다.
create index ix_knw_adt_reviewed on knw_adt (tnn_id, ((aft_json ->> 'reviewedSeq')::bigint)) where evt_kind = 'REVIEWED';
