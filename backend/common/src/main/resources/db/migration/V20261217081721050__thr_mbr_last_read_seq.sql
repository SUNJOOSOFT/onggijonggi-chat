-- 04·DATA
-- 변경 이유: 협업방의 안 읽은 메시지 수를 세려면 참가자마다 어디까지 읽었는지가 필요하다(#236). 나갔다 다시 들어오면 새로 세야 해서
--           사람이 아니라 참가 행(thr_mbr)에 둔다.
-- 기존 데이터 전제: 배포 전의 메시지는 모두 읽은 것으로 본다. 채우지 않으면 첫날 모든 방에 예전 대화가 안 읽음으로 뜬다.
-- 이관·중단 조건: 되돌릴 때는 이 컬럼만 지운다. 이전 버전 앱은 이 컬럼을 쓰지 않는다.

-- 마지막으로 읽은 msg.seq. 비어 있으면 아직 방을 연 적이 없다는 뜻이고, 그때는 참가한 시각 뒤의 메시지만 안 읽음으로 센다.
alter table thr_mbr add column last_read_seq bigint;

update thr_mbr p
   set last_read_seq = (select max(m.seq) from msg m where m.thr_id = p.thr_id)
 where p.status = 'ACTIVE';
