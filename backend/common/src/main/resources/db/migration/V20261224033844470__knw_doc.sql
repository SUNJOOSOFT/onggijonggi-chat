-- 04·DATA
-- 변경 이유: 관리자가 올린 회사 자료(서류철)를 워크스페이스 노드에 붙여 보관하고, 버전과 처리 회차, 지울 원본을 남긴다(#536).
-- 기존 데이터 전제: 새 테이블이라 기존 데이터에 영향이 없다. wrk_node에는 서류철이 붙은 노드를 끄지 못하게 하는 트리거 하나를 더한다.
-- 이관·중단 조건: 이관할 데이터가 없다. 되돌릴 때는 wrk_node의 트리거와 이 테이블들만 지운다. 이전 버전 앱은 쓰지 않는다.

set local lock_timeout = '10s';

create table knw_doc (
    id          uuid         not null,
    tnn_id      uuid         not null,
    wrk_node_id uuid         not null,
    title       varchar(255) not null,
    -- 전문가 표시. 'common'과 전문가 키(sol·fin·law)다. 전문가가 늘 수 있어 값 목록은 DB로 묶지 않는다.
    agn         text[]       not null,
    -- 처리가 끝난 현재 버전. 첫 처리가 끝나기 전에는 비어 있다.
    cur_ver_id  uuid,
    status      varchar(16)  not null default 'ACTIVE',
    user_id     uuid         not null,
    created_at  timestamptz  not null default now(),
    updated_at  timestamptz  not null default now(),
    deleted_at  timestamptz,
    primary key (id),
    -- (회사, 노드) 복합 키라 다른 회사의 노드에는 붙지 않는다.
    constraint fk_knw_doc_node foreign key (tnn_id, wrk_node_id) references wrk_node (tnn_id, id) on delete restrict,
    constraint fk_knw_doc_user foreign key (user_id) references app_user (id) on delete restrict,
    constraint knw_doc_title_value check (title !~ '^[[:space:]]*$'),
    -- array_length는 빈 배열에서 null이라 CHECK를 통과한다. cardinality로 본다.
    constraint knw_doc_agn_value check (cardinality(agn) > 0 and array_position(agn, null::text) is null),
    constraint knw_doc_status_value check (status in ('ACTIVE', 'DELETED')),
    constraint knw_doc_status_time check ((status = 'DELETED') = (deleted_at is not null))
);
create index ix_knw_doc_node on knw_doc (wrk_node_id) where status = 'ACTIVE';

-- 버전·회차에는 회사 id를 두지 않는다. FK로 문서에 묶여 있어 문서의 회사를 조인으로 읽으면 된다.
create table knw_doc_ver (
    id           uuid         not null,
    doc_id       uuid         not null,
    ver_seq      integer      not null,
    file_name    varchar(255) not null,
    file_size    bigint       not null,
    content_hash varchar(64)  not null,
    -- PROCESSING은 처리 대기를 포함한다. CANCELLED는 처리 중에 문서가 삭제된 것이다.
    status       varchar(16)  not null default 'PROCESSING',
    user_id      uuid         not null,
    created_at   timestamptz  not null default now(),
    primary key (id),
    constraint fk_knw_doc_ver_doc foreign key (doc_id) references knw_doc (id) on delete restrict,
    constraint fk_knw_doc_ver_user foreign key (user_id) references app_user (id) on delete restrict,
    constraint uq_knw_doc_ver_seq unique (doc_id, ver_seq),
    constraint uq_knw_doc_ver_doc unique (doc_id, id),
    constraint knw_doc_ver_seq_value check (ver_seq > 0),
    -- 크기 상한은 설정(app.knowledge.max-file-size)이라 여기 두지 않는다.
    constraint knw_doc_ver_size_value check (file_size > 0),
    constraint knw_doc_ver_hash_value check (content_hash ~ '^[0-9a-f]{64}$'),
    constraint knw_doc_ver_status_value check (status in ('PROCESSING', 'READY', 'FAILED', 'CANCELLED'))
);
-- 현재 버전은 그 문서의 버전이어야 한다.
alter table knw_doc add constraint fk_knw_doc_current
    foreign key (id, cur_ver_id) references knw_doc_ver (doc_id, id);

-- 처리 회차. thr_doc_run과 같은 상태와 선점 규칙이다. 방 문서 큐와 섞지 않는다.
create table knw_doc_run (
    id         uuid        not null,
    doc_id     uuid        not null,
    ver_id     uuid        not null,
    -- 버전이 아니라 문서 안에서 늘어난다. 가장 큰 DONE 회차가 현재 버전의 처리 결과다.
    run_seq    integer     not null,
    status     varchar(16) not null default 'PENDING',
    att_cnt    integer     not null default 0,
    next_at    timestamptz not null default now(),
    err        varchar(64),
    emb_mdl    varchar(128),
    emb_dim    integer,
    chnk_cnf   varchar(128),
    chunk_cnt  integer,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    primary key (id),
    constraint fk_knw_doc_run_ver foreign key (doc_id, ver_id) references knw_doc_ver (doc_id, id) on delete restrict,
    constraint uq_knw_doc_run_seq unique (doc_id, run_seq),
    constraint knw_doc_run_seq_value check (run_seq > 0),
    constraint knw_doc_run_att_value check (att_cnt >= 0),
    constraint knw_doc_run_status_value check (status in ('PENDING', 'RUNNING', 'DONE', 'FAILED', 'CANCELLED', 'PURGED'))
);
-- 문서당 진행 중 회차는 하나다. 처리 중 새 버전 업로드를 막는 마지막 방어선이다.
create unique index uq_knw_doc_run_active on knw_doc_run (doc_id) where status in ('PENDING', 'RUNNING');
create index ix_knw_doc_run_claim on knw_doc_run (next_at, id) where status in ('PENDING', 'RUNNING');
create index ix_knw_doc_run_sweep on knw_doc_run (updated_at) where status in ('DONE', 'FAILED', 'CANCELLED');

-- 지울 원본. 저장하기 전에 먼저 넣고 등록이 확정되면 뺀다. 남아 있으면 정리 작업이 원본을 지운다.
-- 아직 버전 행이 없을 때 생기므로 FK를 두지 않는다. att_cnt가 0이 아니면 정리가 이미 집어 간 것이다.
create table knw_doc_end (
    ver_id       uuid        not null,
    doc_id       uuid        not null,
    tnn_id       uuid        not null,
    content_hash varchar(64) not null,
    next_at      timestamptz not null,
    att_cnt      integer     not null default 0,
    err          varchar(64),
    primary key (ver_id)
);
create index ix_knw_doc_end_next on knw_doc_end (next_at);

-- 활성 서류철은 활성 노드에만, ROOT가 아닌 곳에만 붙는다.
create or replace function knw_doc_node_guard() returns trigger
language plpgsql
set search_path = pg_catalog, public
as $$
begin
    if new.status <> 'ACTIVE' then
        return new;
    end if;
    if tg_op = 'UPDATE' and new.wrk_node_id is not distinct from old.wrk_node_id and new.status = old.status then
        return new;
    end if;
    -- FOR SHARE로 잡으면 동시에 이 노드를 끄는 쪽(FOR UPDATE)은 이 트랜잭션이 끝나길 기다렸다가 서류철을 본다.
    perform 1 from wrk_node where id = new.wrk_node_id and status = 'ACTIVE' and kind <> 'ROOT' for share;
    if not found then
        raise exception 'knowledge document requires an active non-root workspace node';
    end if;
    return new;
end;
$$;
create trigger trg_knw_doc_node before insert or update of wrk_node_id, status on knw_doc
for each row execute function knw_doc_node_guard();
alter table knw_doc enable always trigger trg_knw_doc_node;

create or replace function wrk_node_knw_doc_guard() returns trigger
language plpgsql
set search_path = pg_catalog, public
as $$
begin
    if old.status = 'ACTIVE' and new.status = 'INACTIVE' then
        -- 이름순으로 trg_wrk_node_guard가 먼저 이 행을 FOR UPDATE로 잡는다. 그 뒤라 막 커밋된 서류철도 보인다.
        if exists (select 1 from knw_doc where wrk_node_id = old.id and status = 'ACTIVE') then
            raise exception 'a workspace with knowledge documents cannot be deactivated';
        end if;
    end if;
    return new;
end;
$$;
create trigger trg_wrk_node_knw_doc before update of status on wrk_node
for each row execute function wrk_node_knw_doc_guard();
alter table wrk_node enable always trigger trg_wrk_node_knw_doc;
