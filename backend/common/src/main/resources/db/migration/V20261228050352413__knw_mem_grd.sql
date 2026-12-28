-- 04·DATA
-- 변경 이유: #545 — 기억이 저장을 부른 순간까지 그 답변이 본 것의 보안 등급을 물려받는다. AI가 고쳐 등록한 방 문서도 같은 등급을 물려받는다.
-- 기존 데이터 전제: 이미 저장된 기억에는 등급이 없다(null). 기밀로 다루고 화면에는 "등급 없음"으로 보인다. 이미 등록된 방 문서의 등급은 그대로다.
-- 이관·중단 조건: 데이터 변경 없음. 되돌릴 때는 칸을 지운다(물려받은 등급이 사라진다). 이전 버전 앱은 이 칸을 쓰지 않아, 칸을 둔 채 앱만 되돌려도 된다.

set local lock_timeout = '10s';

-- grd: 저장할 때 한 번 정하고 바꾸지 않는다. 완전 삭제해도 남긴다 — 이 기억을 쓴 답변의 등급을 나중에 이 값으로 정한다.
-- grd_json: 그 등급의 근거. msg.grd_json과 모양이 같다. 승인하는 관리자가 근거 문서를 볼 때만 읽는다.
alter table knw_mem
    add column grd varchar(16),
    add column grd_json jsonb;
alter table knw_mem add constraint ck_knw_mem_grd check (
    (grd is null or grd in ('NORMAL', 'INTERNAL', 'SECRET')) and (grd is null) = (grd_json is null));

-- ans_grd: AI가 고쳐 등록한 문서가 그 답변에서 물려받은 등급. AI 판정이 없을 때 배포의 기본 등급보다 높으면 이 값을 쓴다. 사람이 올린 문서는 null이다.
alter table thr_doc add column ans_grd varchar(16);
alter table thr_doc add constraint ck_thr_doc_ans_grd check (ans_grd is null or ans_grd in ('NORMAL', 'INTERNAL', 'SECRET'));
