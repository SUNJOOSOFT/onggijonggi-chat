-- 04·DATA
-- 변경 이유: 협업방의 회의록 답변에서 정한 것, 아직 안 정한 것, 할 일을 사람이 확인해 남긴다(#619). 다음 회의에서 이어 이야기하고, 고른 것은 기억(knw_mem)으로 보낸다.
-- 기존 데이터 전제: 새 테이블 둘이라 기존 데이터에 영향이 없다.
-- 이관·중단 조건: 이관할 데이터가 없다. 되돌릴 때는 두 테이블만 지운다. 이미 보낸 기억은 knw_mem에 그대로 남는다. 이전 버전 앱은 두 테이블을 쓰지 않는다.

set local lock_timeout = '10s';

-- 회의 기록. 회의록 답변 하나에 지우지 않은 것은 하나다. 초안도 이 행에 있다.
-- status: DRAFTING 초안을 만드는 중, DRAFTED 초안이 다 됨, FAILED 초안을 만들지 못함, SAVED 사람이 남김, DELETED 지움(글은 없애고 누가 언제인지만 남김).
create table thr_mtn (
    id           uuid        not null,
    tnn_id       uuid        not null,
    thr_id       uuid        not null,
    ans_msg_id   uuid        not null,
    status       varchar(16) not null default 'DRAFTING',
    -- 회의록이 본 메시지 번호의 구간들. [[1,23],[40,60]]처럼 양끝을 포함한다.
    seq_json     jsonb       not null,
    msg_cnt      integer     not null,
    frs_at       timestamptz not null,
    last_at      timestamptz not null,
    -- 회의록 답변이 물려받은 등급과 구간 안 첨부. 판정 전인 것이 있어 등급 하나로 적지 않고 읽을 때 푼다(thr_out과 같다).
    grd_json     jsonb       not null,
    -- 바뀔 때마다 하나씩 는다. 화면이 보고 있던 값과 다르면 거절한다.
    ver          integer     not null default 0,
    -- 초안 만들기를 몇 번째 시작했나. 결과를 적을 때 견주어, 뒤에 다시 시작한 것이 있으면 앞의 것은 적지 않는다.
    att_cnt      integer     not null default 0,
    -- 초안. {"done":읽은 조각 수,"total":조각 수,"lines":[…]}. 너무 길어 담지 못한 앞부분이 있으면 그 메시지 수를 "skipped"에 적는다. 남기거나 지우면 비운다.
    drf_json     jsonb,
    created_at   timestamptz not null default now(),
    -- 남긴 사람과 때.
    user_id      uuid,
    completed_at timestamptz,
    -- 남긴 뒤 마지막으로 고친 사람과 때.
    updated_by   uuid,
    updated_at   timestamptz,
    deleted_by   uuid,
    deleted_at   timestamptz,
    primary key (id),
    constraint ux_thr_mtn_thr_id unique (tnn_id, thr_id, id),
    constraint fk_thr_mtn_answer foreign key (tnn_id, thr_id, ans_msg_id) references msg (tnn_id, thr_id, id) on delete cascade,
    constraint fk_thr_mtn_user foreign key (user_id) references app_user (id) on delete restrict,
    constraint fk_thr_mtn_updater foreign key (updated_by) references app_user (id) on delete restrict,
    constraint fk_thr_mtn_deleter foreign key (deleted_by) references app_user (id) on delete restrict,
    constraint thr_mtn_status_value check (status in ('DRAFTING', 'DRAFTED', 'FAILED', 'SAVED', 'DELETED')),
    constraint thr_mtn_seq_value check (jsonb_typeof(seq_json) = 'array' and jsonb_array_length(seq_json) > 0),
    constraint thr_mtn_draft_value check ((drf_json is not null) = (status in ('DRAFTING', 'DRAFTED', 'FAILED'))),
    constraint thr_mtn_saved_value check ((user_id is not null) = (status in ('SAVED', 'DELETED')) and (user_id is null) = (completed_at is null)),
    constraint thr_mtn_updated_value check ((updated_by is null) = (updated_at is null)),
    constraint thr_mtn_deleted_value check ((deleted_by is not null) = (status = 'DELETED') and (deleted_by is null) = (deleted_at is null))
);

-- 두 사람이 함께 눌러도 초안과 기록은 하나다. 지운 뒤에는 다시 남길 수 있다.
create unique index ux_thr_mtn_answer on thr_mtn (ans_msg_id) where status <> 'DELETED';
-- 방의 기록 목록과, 방을 지울 때 메시지마다 도는 연쇄 삭제가 함께 쓴다.
create index ix_thr_mtn_thr_answer on thr_mtn (thr_id, ans_msg_id);

create trigger trg_thr_mtn_copy_tnn_id
before insert on thr_mtn
for each row execute function copy_thr_tnn_id();

-- 회의 기록의 줄. kind: DECIDED 정한 것, OPEN 아직 안 정함, TODO 할 일.
-- 줄을 빼거나, 기록을 지우거나, 보낸 기억이 완전 삭제되면 글을 비우고 deleted_at을 적는다. 행은 남긴다 — 보낸 기억이 회의에서 온 것인지를 이 행으로 안다.
create table thr_mtn_item (
    id          uuid         not null,
    tnn_id      uuid         not null,
    thr_id      uuid         not null,
    mtn_id      uuid         not null,
    -- 기록 안의 순서.
    item_seq    integer      not null,
    -- 안건 이름. 같은 이름끼리 한 안건으로 보인다.
    tpc         varchar(60),
    kind        varchar(16)  not null,
    content     varchar(300),
    rsn         varchar(300),
    -- 고르지 않은 안. [{"text":…,"reason":…}]
    opt_json    jsonb,
    -- 언제부터.
    vld_from    date,
    -- 할 일의 담당과 기한.
    own         varchar(60),
    due         date,
    -- 맡은 전문가(sol·fin·law). 비어 있으면 맡을 전문가 없음이다. 모든 전문가(common)는 기억으로 보낼 때만 고를 수 있다.
    agn         text[]       not null,
    -- 근거가 된 메시지 번호. 사람이 직접 쓴 줄은 비어 있다.
    msg_seq     bigint[]     not null default '{}',
    -- 그 이야기가 마지막으로 나온 때.
    last_at     timestamptz  not null,
    -- 이어지는 지난 줄. 다른 방의 줄일 수도 있어 같은 방으로 묶지 않는다. 지난 줄이 없어지면 이어짐만 끊는다.
    prv_id      uuid,
    -- 사람이 [닫기]로 닫음. 뒤의 줄이 정하거나 바꾼 것은 적지 않고 읽을 때 센다.
    end_user_id uuid,
    end_at      timestamptz,
    -- 보낸 기억들. 마지막이 지금 것이다. 기억 행은 지워지지 않아 외래 키를 두지 않는다.
    mem_id      uuid[]       not null default '{}',
    created_at  timestamptz  not null default now(),
    deleted_at  timestamptz,
    primary key (id),
    constraint fk_thr_mtn_item_mtn foreign key (tnn_id, thr_id, mtn_id) references thr_mtn (tnn_id, thr_id, id) on delete cascade,
    constraint fk_thr_mtn_item_previous foreign key (prv_id) references thr_mtn_item (id) on delete set null,
    constraint fk_thr_mtn_item_closer foreign key (end_user_id) references app_user (id) on delete restrict,
    constraint thr_mtn_item_kind_value check (kind in ('DECIDED', 'OPEN', 'TODO')),
    constraint thr_mtn_item_agn_value check (array_position(agn, null::text) is null and array_position(agn, 'common') is null),
    constraint thr_mtn_item_text_value check (tpc !~ '^[[:space:]]*$' and content !~ '^[[:space:]]*$'),
    constraint thr_mtn_item_closed_value check ((end_user_id is null) = (end_at is null)),
    constraint thr_mtn_item_deleted_value check (case when deleted_at is null then tpc is not null and content is not null
        else tpc is null and content is null and rsn is null and opt_json is null and own is null end),
    constraint thr_mtn_item_previous_value check (prv_id <> id)
);

create index ix_thr_mtn_item_mtn on thr_mtn_item (thr_id, mtn_id);
create index ix_thr_mtn_item_previous on thr_mtn_item (prv_id) where prv_id is not null;
create index ix_thr_mtn_item_memory on thr_mtn_item using gin (mem_id);

create trigger trg_thr_mtn_item_copy_tnn_id
before insert on thr_mtn_item
for each row execute function copy_thr_tnn_id();
