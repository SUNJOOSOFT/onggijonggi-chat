-- 04·DATA
-- 변경 이유: #545 — 서류철에 보안 등급(일반 NORMAL, 대외비 INTERNAL, 기밀 SECRET)을 매긴다. 등급이 정해져야 검색에 쓰이고, 기밀은 COMMON에 두지 못한다.
--   AI 판정은 버전의 태그에, 관리자가 고른 등급은 문서에 둔다.
-- 기존 데이터 전제: 이미 등록된 서류철에는 등급이 없다. 관리자가 고를 때까지 검색에서 빠진다. 태깅을 켠 배포에서는 ETL이 현재 버전을 다시 판정한다.
-- 이관·중단 조건: 데이터 변경 없음. 되돌릴 때는 칸을 지운다(고른 등급이 사라진다). 이전 버전 앱은 이 칸을 쓰지 않아, 칸을 둔 채 앱만 되돌려도 된다.

set local lock_timeout = '10s';

-- AI가 판정한 등급과 한 줄 이유. 등급 칸이 생기기 전의 태그이거나 모델이 등급을 답하지 않았으면 null이다(판정 전).
alter table knw_doc_tag
    add column grd varchar(16),
    add column grd_rsn varchar(200);
alter table knw_doc_tag add constraint ck_knw_doc_tag_grd check (
    (grd is null or (ctg is not null and grd in ('NORMAL', 'INTERNAL', 'SECRET')))
    and (grd_rsn is null or grd is not null));

-- hmn_grd: 관리자가 고른 등급. 최종 등급은 현재 버전의 AI 판정과 이 값 중 높은 쪽이고 chc_grd가 예외를 만든다(KnowledgeGrade).
-- chc_grd, chc_ver_id: AI 판정보다 낮출 때 관리자가 확인한 판정과 그 버전. 현재 버전이 달라지면 낮추기가 풀린다.
-- last_grd: 지울 때의 최종 등급. 그 문서를 쓴 답변의 등급을 나중에 이 값으로 정한다. 정해지지 않은 채 지웠으면 null이다.
alter table knw_doc
    add column hmn_grd varchar(16),
    add column hmn_grd_user_id uuid references app_user (id) on delete restrict,
    add column chc_grd varchar(16),
    add column chc_ver_id uuid,
    add column last_grd varchar(16);
alter table knw_doc add constraint fk_knw_doc_chc_ver
    foreign key (id, chc_ver_id) references knw_doc_ver (doc_id, id);
alter table knw_doc add constraint ck_knw_doc_hmn_grd check (
    (hmn_grd is null or hmn_grd in ('NORMAL', 'INTERNAL', 'SECRET'))
    and (hmn_grd is null) = (hmn_grd_user_id is null)
    and (chc_grd is null) = (chc_ver_id is null)
    and (chc_grd is null or (hmn_grd is not null
        and (hmn_grd, chc_grd) in (('NORMAL', 'INTERNAL'), ('NORMAL', 'SECRET'), ('INTERNAL', 'SECRET')))));
alter table knw_doc add constraint ck_knw_doc_last_grd check (
    last_grd is null or (status = 'DELETED' and last_grd in ('NORMAL', 'INTERNAL', 'SECRET')));
