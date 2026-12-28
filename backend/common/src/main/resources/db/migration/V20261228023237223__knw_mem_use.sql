-- 04·DATA
-- 변경 이유: 어느 기억이 어느 답변에 언제 쓰였는지 남긴다(#541). 기억 관리 화면(#542)이 쓰인 답변과 오래 쓰이지 않은 기억을 여기서 읽는다.
-- 기존 데이터 전제: 새 테이블이라 기존 데이터에 영향이 없다.
-- 이관·중단 조건: 이관할 데이터가 없다. 되돌릴 때는 이 테이블만 지운다. 이전 버전 앱은 쓰지 않는다.

-- 방이 지워지면 답변도 지워지지만 쓰인 기록은 남아야 해서 답변에 FK를 두지 않는다. 기억에도 두지 않는다 — 답변을 저장하는 길이 취소·대체가 잡은
-- 기억 행의 잠금을 기다리지 않게 한다.
create table knw_mem_use (
    mem_id     uuid        not null,
    msg_id     uuid        not null,
    created_at timestamptz not null default now(),
    primary key (mem_id, msg_id)
);
