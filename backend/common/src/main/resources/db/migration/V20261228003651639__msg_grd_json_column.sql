-- 04·DATA
-- 변경 이유: AI 답변과 AI가 만든 문서가, 만들 때 모델이 본 방 문서의 등급을 물려받아 남긴다(#544). 답변을 방 밖에 쓸 때(#545) 이 값을 본다.
-- 바뀌는 것: msg와 thr_out에 비어 있어도 되는 칸 grd_json을 하나씩 더한다. 있던 행은 바꾸지 않는다.
-- 모양: {"grade":"SECRET","docs":{"<방 문서 id>":"INTERNAL","<방 문서 id>":null}}. docs의 null은 저장할 때 판정 전이던 문서이고, 하나라도 있으면
-- grade는 SECRET이다. 실제 등급은 docs로 다시 계산한다. 이때 docs로 알 수 없는 앞 답변의 등급이 있으면 "floor":"INTERNAL"을 함께 적는다.
-- 기존 데이터 전제: 옛 답변과 옛 출력은 null로 남는다. 옛 답변의 등급은 src_json의 방 문서 근거로 계산하고, 옛 출력에는 등급을 보이지 않는다.
-- 이관·중단 조건: 이관할 데이터가 없다. 되돌릴 때는 두 칸만 지운다. 이전 버전 앱은 이 칸을 쓰지 않아, 칸이 있는 채로 앱만 되돌려도 된다.

set local lock_timeout = '10s';

alter table msg add column grd_json jsonb;
alter table thr_out add column grd_json jsonb;
