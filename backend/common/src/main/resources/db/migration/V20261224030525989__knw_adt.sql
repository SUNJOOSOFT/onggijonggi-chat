-- 04·DATA: 공통 지식 변경 기록(#543). 지침·서류철·스킬·기억·등급의 변경을 고칠 수 없는 기록 하나에 남기고,
-- 회사별 해시 사슬로 손댄 흔적을 찾는다. 권한 감사(authz_adt)와는 따로 둔다. 쓰기는 KnowledgeAuditWriter 하나로만 한다.
-- 기존 데이터 전제: 없다(새 테이블).
-- 이관·중단 조건: 없다.

-- 회사마다 마지막 기록의 순번과 해시(사슬 끝). 마지막 기록이 지워지면 남은 사슬은 멀쩡해 보여서 따로 둔다.
-- 기록할 때 이 행을 잠가 순서를 세운다. tnn FK는 두지 않는다 — FK 검사가 tnn 행을 잠가(FOR KEY SHARE)
-- 권한 관리의 FOR UPDATE와 서로 기다리게 된다. 회사가 있는지는 KnowledgeAuditWriter가 이 행을 만들 때 본다.
create table knw_adt_tail (
    tnn_id    uuid        not null,
    last_seq  bigint      not null,
    last_hash varchar(64),
    primary key (tnn_id),
    constraint knw_adt_tail_start check (last_seq >= 0 and (last_seq = 0) = (last_hash is null))
);

-- 기본키가 (회사, 순번)이라 같은 순번이 두 번 생기지 않는다(사슬이 갈라지지 않는 마지막 방어선).
-- 회사·노드는 FK 없이 그때의 값만 둔다(위와 같은 이유. 노드 비활성화도 wrk_node 행을 FOR UPDATE로 잠근다).
create table knw_adt (
    tnn_id           uuid         not null,
    seq              bigint       not null,
    trg_kind         varchar(16)  not null,
    -- 버전이 바뀌어도 같은 값이어야 한다. 지침은 칸(회사 + 전문가 키)을 가리킨다. 버전 행의 id를 넣으면 한 대상의 이력을 모을 수 없다.
    trg_id           uuid         not null,
    wrk_node_id      uuid,
    -- 동작 이름은 뒤 기능들이 더하므로 제약으로 묶지 않는다.
    evt_kind         varchar(32)  not null,
    act_kind         varchar(16)  not null,
    act_user_id      uuid,
    -- 시스템 변경의 출처. 값 목록은 KnowledgeActor.Source에만 둔다.
    src_kind         varchar(16),
    rsn              varchar(500),
    -- jsonb가 아니라 json이다. jsonb는 키 순서와 숫자 표기를 바꿔, 읽어서 다시 계산한 해시가 달라진다.
    bfr_json         json,
    aft_json         json,
    -- 본문(지침 글·기억 문장·문서)은 해시만 남긴다.
    bfr_content_hash varchar(64),
    aft_content_hash varchar(64),
    req_key          uuid         not null,
    -- 요청 내용의 지문. 같은 키로 다른 내용이 왔는지 가린다. 전후 값으로는 가릴 수 없다 — 재전송 때 이전 값은 이미 바뀌어 있다.
    req_fgpt         varchar(64)  not null,
    -- 해시에 들어가는 값이라 기본값 없이 쓰는 쪽이 정한다.
    created_at       timestamptz  not null,
    prv_hash         varchar(64),
    hash             varchar(64)  not null,
    primary key (tnn_id, seq),
    constraint uq_knw_adt_req unique (tnn_id, req_key),
    constraint fk_knw_adt_actor foreign key (act_user_id) references app_user (id) on delete restrict,
    constraint knw_adt_target_value check (trg_kind in ('INSTRUCTION', 'FOLDER', 'SKILL', 'MEMORY', 'GRADE')),
    constraint knw_adt_actor_value check (
        (act_kind = 'USER' and act_user_id is not null and src_kind is null)
        or (act_kind = 'SYSTEM' and act_user_id is null and src_kind is not null)),
    -- 본문이 실수로 들어오지 못하게 해시 모양만 받는다.
    constraint knw_adt_content_hash check (bfr_content_hash ~ '^[0-9a-f]{64}$' and aft_content_hash ~ '^[0-9a-f]{64}$'),
    constraint knw_adt_start check (seq > 0 and (seq = 1) = (prv_hash is null))
);

-- 기록은 UPDATE·DELETE·TRUNCATE를 모두 거부한다. replica 모드에서도 우회되지 않게 ENABLE ALWAYS로 고정한다.
create or replace function knw_adt_append_only()
returns trigger
language plpgsql
set search_path = pg_catalog, public
as $$
begin
    raise exception 'knowledge audit rows are append-only';
end;
$$;

create trigger trg_knw_adt_append_only
before update or delete on knw_adt
for each row execute function knw_adt_append_only();
create trigger trg_knw_adt_no_truncate
before truncate on knw_adt
for each statement execute function knw_adt_append_only();
alter table knw_adt enable always trigger trg_knw_adt_append_only;
alter table knw_adt enable always trigger trg_knw_adt_no_truncate;
