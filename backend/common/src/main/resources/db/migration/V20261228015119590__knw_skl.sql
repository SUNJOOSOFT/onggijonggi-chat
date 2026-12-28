-- 04·DATA
-- 변경 이유: 회사마다 다른 업무 절차(조직 스킬)를 노드에 붙여 저장하고, 저장할 때마다 버전을 남긴다(#540). 제품 내장 스킬(#539)은 코드에 있다.
-- 기존 데이터 전제: 새 테이블이라 기존 데이터에 영향이 없다. wrk_node에는 사용 중인 스킬이 붙은 노드를 끄지 못하게 하는 트리거 하나를 더한다.
-- 이관·중단 조건: 이관할 데이터가 없다. 되돌릴 때는 wrk_node의 트리거와 이 테이블들만 지운다. 이전 버전 앱은 쓰지 않는다.

set local lock_timeout = '10s';

create table knw_skl (
    id          uuid         not null,
    tnn_id      uuid         not null,
    wrk_node_id uuid         not null,
    -- 모델이 부르는 이름. 만든 뒤 바꾸지 않는다. 내장 스킬의 이름과 겹치지 않는지는 앱이 본다.
    name        varchar(64)  not null,
    -- 전문가 표시. knw_doc.agn과 같다.
    agn         text[]       not null,
    status      varchar(16)  not null default 'ACTIVE',
    -- 지금 쓰는 버전(knw_skl_ver.ver).
    cur_ver     integer      not null,
    -- 초안이 나온 방. 방이 지워져도 남기려고 FK를 두지 않는다. 아직 넣는 곳이 없다.
    src_thr_id  uuid,
    created_at  timestamptz  not null default now(),
    updated_at  timestamptz  not null default now(),
    deleted_at  timestamptz,
    primary key (id),
    -- (회사, 노드) 복합 키라 다른 회사의 노드에는 붙지 않는다.
    constraint fk_knw_skl_node foreign key (tnn_id, wrk_node_id) references wrk_node (tnn_id, id) on delete restrict,
    constraint knw_skl_name_value check (name ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    constraint knw_skl_agn_value check (cardinality(agn) > 0 and array_position(agn, null::text) is null),
    constraint knw_skl_status_value check (status in ('ACTIVE', 'DISABLED', 'DRAFT', 'DELETED')),
    constraint knw_skl_status_time check ((status = 'DELETED') = (deleted_at is not null))
);
-- 지운 스킬의 이름은 다시 쓸 수 있다. 같은 이름을 동시에 만들 때 하나만 남기는 것도 이 인덱스다.
create unique index uq_knw_skl_name on knw_skl (tnn_id, name) where status <> 'DELETED';
create index ix_knw_skl_node on knw_skl (wrk_node_id) where status <> 'DELETED';

-- 저장할 때마다 한 줄이고 고치지 않는다. 길이 상한은 앱만 본다 — CHECK에 걸리면 PostgreSQL 오류 문구에 본문이 실린다.
create table knw_skl_ver (
    skl_id     uuid        not null,
    ver        integer     not null,
    lbl        text        not null,
    dsc        text        not null,
    content    text        not null,
    -- 되돌리기로 만든 버전이면 글을 가져온 버전 번호.
    src_ver    integer,
    user_id    uuid        not null,
    created_at timestamptz not null default now(),
    primary key (skl_id, ver),
    constraint fk_knw_skl_ver_skl foreign key (skl_id) references knw_skl (id) on delete restrict,
    constraint fk_knw_skl_ver_user foreign key (user_id) references app_user (id) on delete restrict,
    constraint knw_skl_ver_start check (ver > 0),
    constraint knw_skl_ver_src_past check (src_ver > 0 and src_ver < ver)
);
-- 현재 버전은 그 스킬의 버전이어야 한다. 스킬과 첫 버전은 서로를 가리켜 커밋할 때 본다.
alter table knw_skl add constraint fk_knw_skl_current
    foreign key (id, cur_ver) references knw_skl_ver (skl_id, ver) deferrable initially deferred;

-- 스킬은 활성 노드에만, ROOT가 아닌 곳에만 붙는다. 사용하지 않는 스킬은 노드를 끄는 것을 막지 않으므로, 다시 쓸 때도 노드를 본다.
create or replace function knw_skl_node_guard() returns trigger
language plpgsql
set search_path = pg_catalog, public
as $$
begin
    if new.status = 'DELETED' then
        return new;
    end if;
    if tg_op = 'UPDATE' and new.wrk_node_id is not distinct from old.wrk_node_id
       and (new.status = old.status or new.status <> 'ACTIVE') then
        return new;
    end if;
    -- FOR SHARE로 잡으면 동시에 이 노드를 끄는 쪽(FOR UPDATE)은 이 트랜잭션이 끝나길 기다렸다가 스킬을 본다.
    perform 1 from wrk_node where id = new.wrk_node_id and status = 'ACTIVE' and kind <> 'ROOT' for share;
    if not found then
        raise exception 'knowledge skill requires an active non-root workspace node';
    end if;
    return new;
end;
$$;
create trigger trg_knw_skl_node before insert or update of wrk_node_id, status on knw_skl
for each row execute function knw_skl_node_guard();
alter table knw_skl enable always trigger trg_knw_skl_node;

create or replace function wrk_node_knw_skl_guard() returns trigger
language plpgsql
set search_path = pg_catalog, public
as $$
begin
    if old.status = 'ACTIVE' and new.status = 'INACTIVE' then
        -- 이름순으로 trg_wrk_node_guard가 먼저 이 행을 FOR UPDATE로 잡는다. 그 뒤라 막 커밋된 스킬도 보인다.
        if exists (select 1 from knw_skl where wrk_node_id = old.id and status = 'ACTIVE') then
            raise exception 'a workspace with active skills cannot be deactivated';
        end if;
    end if;
    return new;
end;
$$;
create trigger trg_wrk_node_knw_skl before update of status on wrk_node
for each row execute function wrk_node_knw_skl_guard();
alter table wrk_node enable always trigger trg_wrk_node_knw_skl;
