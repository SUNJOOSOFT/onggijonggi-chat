-- 04·DATA
-- 변경 이유: 협업방에서 답변이 시작되기 전에 끝난 @AI 요청(대기열 초과·시작 전 취소·방 닫힘)을 적어 둔다(#505).
--           이런 요청은 AI 답변 행이 남지 않아, 답하지 못하고 끝난 요청을 다음 턴 문맥에서 빼는 필터(#482)가 거르지 못했다.
--           사람 메시지 행에 표시를 덧쓰지 않는 것은, 완료된 msg 행의 UPDATE를 트리거가 막기 때문이다(msg_block_terminal_update).
-- 기존 데이터 전제: 새 테이블이라 기존 데이터에 영향이 없다. 배포 전에 끝난 요청은 기록이 없어 지금처럼 거르지 못한다.
-- 이관·중단 조건: 이관할 데이터가 없다. 되돌릴 때는 이 테이블만 지운다. 이전 버전 앱은 이 테이블을 쓰지 않는다.

-- 한 요청(사람 메시지)에 한 줄. 같은 메시지를 다시 물어(#486) 또 시작 전에 끝나면 마지막 결과로 덮어쓴다.
-- 상태 값은 1:1 방이 닫힌 답변 행에 남기는 것과 같다: 대기열 초과는 DENIED, 취소는 CANCELLED, 방 닫힘은 FAILED.
-- 방·메시지가 지워지면 함께 지워진다.
create table msg_ans_end (
    msg_id uuid primary key,
    tnn_id uuid not null,
    thr_id uuid not null,
    status varchar(16) not null check (status in ('DENIED', 'CANCELLED', 'FAILED')),
    ended_at timestamptz not null default now(),
    constraint fk_msg_ans_end_msg foreign key (tnn_id, thr_id, msg_id) references msg(tnn_id, thr_id, id) on delete cascade
);

-- tnn_id는 다른 자식 표처럼 DB가 방(thr)에서 복사한다(copy_thr_tnn_id). 앱이 넣은 값은 이 값으로 덮어쓴다.
create trigger trg_msg_ans_end_copy_tnn_id
before insert on msg_ans_end
for each row execute function copy_thr_tnn_id();
