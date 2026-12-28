-- 04·DATA
-- 변경 이유: 협업방 대화를 배경에서 안건별로 요약해 둔다(#532). AI를 부르면 최근 메시지만 읽어, 앞서 정한 결정·수치를 모른 채 답했다.
-- 기존 데이터 전제: 새 테이블이라 기존 데이터에 영향이 없다. 요약 줄이 없는 방은 처음부터 요약한다.
-- 이관·중단 조건: 이관할 데이터가 없다. 되돌릴 때는 두 테이블만 지운다. 이전 버전 앱은 이 테이블을 쓰지 않는다.

set local lock_timeout = '10s';

-- 방마다 한 줄. last_seq는 요약하려고 훑은 마지막 사람·AI 메시지의 번호다(-1이면 아직 없음).
-- 요약하는 동안 상태를 적지 않는다. 결과를 넣을 때 last_seq가 읽었던 값 그대로일 때만 옮겨, 두 번 돌거나 중간에 죽어도 한 번만 반영된다.
-- att_cnt는 같은 이유(err)로 이어진 실패 수, next_at은 다시 해 볼 때다. err: OUTPUT 결과를 못 씀, REJECTED 모델이 거절, TIMEOUT 시간 초과,
-- NAMES 발언자 이름을 못 찾음.
create table thr_smm (
    thr_id uuid primary key,
    tnn_id uuid not null,
    last_seq bigint not null default -1 check (last_seq >= -1),
    att_cnt integer not null default 0 check (att_cnt >= 0),
    next_at timestamptz not null default now(),
    err varchar(64),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    constraint fk_thr_smm_thr foreign key (tnn_id, thr_id) references thr(tnn_id, id) on delete cascade
);

-- tnn_id는 다른 자식 표처럼 DB가 방(thr)에서 복사한다(copy_thr_tnn_id).
create trigger trg_thr_smm_copy_tnn_id
before insert on thr_smm
for each row execute function copy_thr_tnn_id();

-- 요약 항목. 더하기만 하고 고치지 않는다 — 협업방 메시지는 고치거나 하나씩 지울 수 없다.
-- kind: DECISION 결정, CORRECTION 정정(앞에서 정한 것을 바꿈), FIGURE 수치, TASK 할 일, POINT 논의, UNCLEAR 애매함, OFF_WORK 업무 외,
--       SKIPPED 요약하지 못한 구간(모델이 아니라 서버가 적는다).
-- tpc 안건 이름, ctg 분야(문서 태깅과 같은 목록, 고르지 못하면 null), frs_seq~last_seq 원문 메시지 번호(양끝 포함).
create table thr_smm_item (
    id uuid primary key,
    tnn_id uuid not null,
    thr_id uuid not null,
    kind varchar(16) not null check (kind in ('DECISION', 'CORRECTION', 'FIGURE', 'TASK', 'POINT', 'UNCLEAR', 'OFF_WORK', 'SKIPPED')),
    tpc varchar(60) not null,
    ctg varchar(64),
    content varchar(400) not null,
    frs_seq bigint not null check (frs_seq >= 0),
    last_seq bigint not null,
    created_at timestamptz not null default now(),
    constraint fk_thr_smm_item_thr foreign key (tnn_id, thr_id) references thr(tnn_id, id) on delete cascade,
    check (frs_seq <= last_seq)
);

create index ix_thr_smm_item_thr_frs on thr_smm_item(thr_id, frs_seq);

create trigger trg_thr_smm_item_copy_tnn_id
before insert on thr_smm_item
for each row execute function copy_thr_tnn_id();
