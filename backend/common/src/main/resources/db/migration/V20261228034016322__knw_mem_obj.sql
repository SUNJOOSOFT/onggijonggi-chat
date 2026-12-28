-- 04·DATA
-- 변경 이유: 기억이 틀렸다고 알리는 이의 요청을 남기고, 승인을 기다리던 기억을 반려한 이유를 요청한 사람에게 보인다. 관리자가 승인하면서 고쳤거나 옮긴 기억을
--           그대로인 것과 가른다(#542).
-- 기존 데이터 전제: 새 테이블과 새 칸 둘이다. rsn은 비어 있고 edt는 false다 — 지금까지는 고쳐 승인하거나 옮길 수 없었다.
-- 이관·중단 조건: 이관할 데이터가 없다. 되돌릴 때는 이 테이블과 knw_mem의 rsn·edt만 지운다. 이전 버전 앱은 쓰지 않는다.

set local lock_timeout = '10s';

-- 반려한 이유. 변경 기록에는 해시만 남기고 글은 여기에만 둔다. 완전 삭제가 함께 지운다.
alter table knw_mem add column rsn varchar(300);
-- 관리자가 승인하면서 문장이나 노드를 바꿨거나 확정한 뒤 옮겼는가. 그러면 요청한 사람이 취소할 수 없고, 원래 방의 답변 아래에도 보이지 않는다.
alter table knw_mem add column edt boolean not null default false;

create table knw_mem_obj (
    id          uuid         not null,
    tnn_id      uuid         not null,
    mem_id      uuid         not null,
    user_id     uuid         not null,
    -- 요청을 남긴 방. 방이 지워져도 요청은 남으므로 FK를 두지 않는다.
    thr_id      uuid         not null,
    -- 틀린 이유와 고칠 문장(선택). 기억을 완전 삭제하면 처리한 이유, salt와 함께 지운다. 다른 기억의 열린 요청도 지운 문장을 담고 있으면 글만 지운다.
    rsn         varchar(300),
    fact        varchar(300),
    -- 변경 기록(knw_adt)의 해시에 섞은 값. knw_mem.salt와 같은 이유로 둔다.
    salt        varchar(64),
    status      varchar(16)  not null default 'OPEN',
    prc_user_id uuid,
    prc_rsn     varchar(300),
    prc_at      timestamptz,
    -- 이 요청을 받아들여 새로 생긴 기억. 관리자가 제안을 다듬었어도 그 기억을 완전 삭제할 때 제안을 찾아 지운다. 취소로 끝났으면 비어 있다.
    next_mem_id uuid,
    created_at  timestamptz  not null default now(),
    primary key (id),
    constraint fk_knw_mem_obj_memory foreign key (mem_id) references knw_mem (id) on delete restrict,
    constraint fk_knw_mem_obj_next foreign key (next_mem_id) references knw_mem (id) on delete restrict,
    constraint fk_knw_mem_obj_user foreign key (user_id) references app_user (id) on delete restrict,
    constraint fk_knw_mem_obj_processor foreign key (prc_user_id) references app_user (id) on delete restrict,
    constraint knw_mem_obj_status_value check (status in ('OPEN', 'ACCEPTED', 'REJECTED')),
    constraint knw_mem_obj_processed check ((status = 'OPEN') = (prc_at is null) and (prc_at is null) = (prc_user_id is null)),
    constraint knw_mem_obj_text check ((rsn is null) = (salt is null) and (rsn is not null or fact is null))
);
create unique index uq_knw_mem_obj_open on knw_mem_obj (mem_id, user_id) where status = 'OPEN';
create index ix_knw_mem_obj_waiting on knw_mem_obj (tnn_id) where status = 'OPEN';
create index ix_knw_mem_obj_room on knw_mem_obj (thr_id, user_id);
