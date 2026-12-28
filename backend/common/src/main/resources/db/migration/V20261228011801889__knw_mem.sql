-- 04·DATA
-- 변경 이유: 협업방에서 "기억해줘"로 남긴 정정·결정을 워크스페이스 노드에 붙여 보관하고, 출처와 대체 관계, 색인 상태를 남긴다(#541).
-- 기존 데이터 전제: 새 테이블이라 기존 데이터에 영향이 없다. wrk_node에는 확정 기억이 붙은 노드를 끄지 못하게 하는 트리거 하나를 더한다.
-- 이관·중단 조건: 이관할 데이터가 없다. 되돌릴 때는 wrk_node의 트리거와 이 테이블만 지운다. 이전 버전 앱은 쓰지 않는다.

set local lock_timeout = '10s';

create table knw_mem (
    id          uuid         not null,
    tnn_id      uuid         not null,
    wrk_node_id uuid         not null,
    -- 전문가 표시. 'common'과 전문가 키(sol·fin·law)다. knw_doc.agn과 같다.
    agn         text[]       not null,
    -- 완전 삭제(#542)는 문장과 salt를 함께 지운다. 그래서 null을 받되 쓰이는 상태에서는 아래 제약이 막는다.
    fact        varchar(300),
    -- 변경 기록(knw_adt)의 문장 해시에 섞은 값. 이 값이 없으면 짧은 문장을 해시에서 추측할 수 있다.
    salt        varchar(64),
    status      varchar(16)  not null,
    -- 출처. 방이 지워져도 기억은 남으므로 FK를 두지 않는다. 방이 없으면 "삭제된 방"이다.
    thr_id      uuid         not null,
    msg_id      uuid         not null,
    ans_msg_id  uuid         not null,
    user_id     uuid         not null,
    -- 부른 전문가. 전문가를 고르지 않은 호출(@AI)은 비어 있다.
    call_agn    varchar(16),
    apv_user_id uuid,
    apv_at      timestamptz,
    created_at  timestamptz  not null default now(),
    vld_from    timestamptz  not null default now(),
    vld_unt     timestamptz,
    -- 대체한(후보면 대체하려는) 이전 기억.
    prv_id      uuid,
    exp_at      timestamptz,
    -- 색인 상태. 색인에 쓰기 전에 WRITING으로 바꿔, 쓰는 도중 멈추거나 취소돼도 지울 것이 남았음을 안다.
    idx_status  varchar(16)  not null default 'NONE',
    emb_mdl     varchar(128),
    primary key (id),
    constraint fk_knw_mem_node foreign key (tnn_id, wrk_node_id) references wrk_node (tnn_id, id) on delete restrict,
    constraint fk_knw_mem_user foreign key (user_id) references app_user (id) on delete restrict,
    constraint fk_knw_mem_approver foreign key (apv_user_id) references app_user (id) on delete restrict,
    constraint fk_knw_mem_previous foreign key (prv_id) references knw_mem (id) on delete restrict,
    constraint knw_mem_agn_value check (cardinality(agn) > 0 and array_position(agn, null::text) is null),
    constraint knw_mem_fact_value check (fact !~ '^[[:space:]]*$'),
    constraint knw_mem_fact_salt check ((fact is null) = (salt is null)),
    constraint knw_mem_fact_live check (fact is not null or status not in ('CANDIDATE', 'CONFIRMED')),
    constraint knw_mem_status_value check (status in ('CANDIDATE', 'CONFIRMED', 'REPLACED', 'REJECTED', 'CANCELLED', 'EXPIRED')),
    constraint knw_mem_approved check (status <> 'CONFIRMED' or (apv_user_id is not null and apv_at is not null)),
    constraint knw_mem_expiry check (status <> 'CANDIDATE' or exp_at is not null),
    constraint knw_mem_index_value check (idx_status in ('NONE', 'WRITING', 'DONE'))
);
create index ix_knw_mem_node on knw_mem (wrk_node_id) where status in ('CANDIDATE', 'CONFIRMED');
create index ix_knw_mem_answer on knw_mem (ans_msg_id);
create index ix_knw_mem_expiry on knw_mem (exp_at) where status = 'CANDIDATE';

-- 유효한 확정 기억은 활성 노드에만, ROOT와 COMMON이 아닌 곳에만 붙는다. 후보와 끝난 기억은 보지 않는다 — 꺼진 노드에서도 취소·만료할 수 있어야 한다.
create or replace function knw_mem_node_guard() returns trigger
language plpgsql
set search_path = pg_catalog, public
as $$
begin
    if new.status <> 'CONFIRMED' or new.vld_unt <= now() then
        return new;
    end if;
    -- FOR SHARE로 잡으면 동시에 이 노드를 끄는 쪽(FOR UPDATE)은 이 트랜잭션이 끝나길 기다렸다가 기억을 본다.
    perform 1 from wrk_node where id = new.wrk_node_id and status = 'ACTIVE' and kind not in ('ROOT', 'COMMON') for share;
    if not found then
        raise exception 'confirmed memory requires an active workspace node other than root and common';
    end if;
    return new;
end;
$$;
create trigger trg_knw_mem_node before insert or update of wrk_node_id, status, vld_unt on knw_mem
for each row execute function knw_mem_node_guard();
alter table knw_mem enable always trigger trg_knw_mem_node;

create or replace function wrk_node_knw_mem_guard() returns trigger
language plpgsql
set search_path = pg_catalog, public
as $$
begin
    if old.status = 'ACTIVE' and new.status = 'INACTIVE' then
        -- 이름순으로 trg_wrk_node_guard가 먼저 이 행을 FOR UPDATE로 잡는다. 그 뒤라 막 커밋된 기억도 보인다.
        if exists (select 1 from knw_mem where wrk_node_id = old.id and status = 'CONFIRMED' and (vld_unt is null or vld_unt > now())) then
            raise exception 'a workspace with confirmed memories cannot be deactivated';
        end if;
    end if;
    return new;
end;
$$;
create trigger trg_wrk_node_knw_mem before update of status on wrk_node
for each row execute function wrk_node_knw_mem_guard();
alter table wrk_node enable always trigger trg_wrk_node_knw_mem;
