-- 04·DATA
-- 변경 이유: #535 — 회사 관리자가 전문가의 역할 설명을 바꾸고, 지침을 이전 버전으로 되돌린다.
--   agn_ins와 agn_ins_ver에 null을 허용하는 칸을 하나씩 더한다.
-- 기존 데이터 전제: 없다. 있던 행은 두 칸이 모두 null이고, 뜻은 "기본 설명을 쓴다"와 "되돌린 버전이 아니다"다.
-- 이관·중단 조건: 데이터 변경 없음. 기본값 없는 칸이라 표를 다시 쓰지 않는다. 표를 읽고 쓰는 중이면 최대 10초 기다리고 실패한다.
-- 되돌리기: 이 칸을 모르는 이전 BFF도 그대로 돈다. 칸까지 없애려면 아래를 실행한다. 바꾼 역할 설명과 "몇 번에서 되돌렸는지"만
--   사라지고 지침 글과 버전은 남는다(두 값의 이력은 knw_adt에도 있다).
--     alter table agn_ins_ver drop column src_ver;
--     alter table agn_ins drop column role;

set local lock_timeout = '10s';

-- 화면에 보이는 역할 설명 한 줄. null이면 제품의 기본 설명을 쓴다. 공통 칸은 늘 null이다. 바꾼 이력은 knw_adt에 전후 글로 남는다.
alter table agn_ins add column role varchar(40);

-- 되돌리기로 만든 버전이면 글을 가져온 버전 번호.
alter table agn_ins_ver add column src_ver integer;
alter table agn_ins_ver add constraint agn_ins_ver_src_past check (src_ver > 0 and src_ver < ver);
