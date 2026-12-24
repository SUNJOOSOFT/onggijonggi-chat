-- 04·DATA
-- 변경 이유: #544 — 방 문서에 보안 등급(일반 NORMAL, 대외비 INTERNAL, 기밀 SECRET)을 매긴다.
--   AI 판정은 회차별 태그에, 사람이 정한 등급은 문서에 둔다.
-- 기존 데이터 전제: 기존 태그에는 등급이 없다. 태깅 프롬프트 버전이 올라 ETL이 다시 판정하고, 그 전까지는 "판정 전"이다.
-- 이관·중단 조건: 데이터 변경 없음. 이미 지워진 문서는 last_grd가 비어 있고, 읽을 때 배포의 기본 등급으로 본다.

set local lock_timeout = '10s';

-- AI가 판정한 등급과 한 줄 이유. 등급 칸이 생기기 전의 태그이거나 모델이 등급을 답하지 않았으면 null이다(판정 전).
alter table thr_doc_tag
    add column grd varchar(16),
    add column grd_rsn varchar(200);
alter table thr_doc_tag add constraint ck_thr_doc_tag_grd check (
    (grd is null or (status = 'DONE' and grd in ('NORMAL', 'INTERNAL', 'SECRET')))
    and (grd_rsn is null or grd is not null));

-- hmn_grd: 사람이 정한 등급. 문서의 최종 등급이 아니다. 최종은 AI 판정과 이 값 중 높은 쪽이고 chc_grd가 예외를 만든다(DocumentGrade).
-- hmn_grd_user_id: hmn_grd를 정한 사람. 자기가 올린 등급만 되돌릴 수 있어 필요하다.
-- chc_grd: AI 판정보다 낮출 때 권한자가 확인한 판정. AI가 이보다 높게 다시 판정하면 낮추기가 풀린다.
--   PENDING은 판정 전에 낮춘 것이라 첫 판정이 나올 때까지만 쓴다.
-- prv_grd: hmn_grd를 정한 사람이 올리기 전에 다른 사람이 정해 둔 등급. 되돌리기는 이 등급과 AI 판정 중 높은 쪽까지만 된다.
--   없으면 남이 올린 등급을 한 번 더 올렸다 되돌려 지울 수 있다.
-- last_grd: 지울 때의 최종 등급. 지운 문서의 태그는 정리되므로, 그 문서를 쓴 답변의 등급을 이 값으로 정한다.
alter table thr_doc
    add column hmn_grd varchar(16),
    add column hmn_grd_user_id uuid references app_user (id) on delete restrict,
    add column chc_grd varchar(16),
    add column prv_grd varchar(16),
    add column last_grd varchar(16);
alter table thr_doc add constraint ck_thr_doc_hmn_grd check (
    (hmn_grd is null or hmn_grd in ('NORMAL', 'INTERNAL', 'SECRET'))
    and (hmn_grd is null) = (hmn_grd_user_id is null)
    and (chc_grd is null or (hmn_grd is not null
        and (hmn_grd, chc_grd) in (('NORMAL', 'INTERNAL'), ('NORMAL', 'SECRET'), ('INTERNAL', 'SECRET'),
            ('NORMAL', 'PENDING'), ('INTERNAL', 'PENDING')))));
alter table thr_doc add constraint ck_thr_doc_prv_grd check (
    prv_grd is null or (hmn_grd is not null
        and (hmn_grd, prv_grd) in (('NORMAL', 'NORMAL'), ('INTERNAL', 'NORMAL'), ('INTERNAL', 'INTERNAL'),
            ('SECRET', 'NORMAL'), ('SECRET', 'INTERNAL'))));
alter table thr_doc add constraint ck_thr_doc_last_grd check (
    last_grd is null or (status = 'DELETED' and last_grd in ('NORMAL', 'INTERNAL', 'SECRET')));

-- 등급 변경 사건. 전후 값과 이유는 공통 지식 변경 기록(knw_adt)에 있어 여기에는 칸을 더하지 않는다.
alter table thr_doc_evt drop constraint thr_doc_evt_evt_kind_check;
alter table thr_doc_evt add constraint thr_doc_evt_evt_kind_check
    check (evt_kind in ('REGISTERED', 'PINNED', 'UNPINNED', 'DELETED', 'REPROCESSED', 'GRADED'));
