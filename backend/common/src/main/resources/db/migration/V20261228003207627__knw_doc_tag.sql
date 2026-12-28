-- 04·DATA
-- 변경 이유: #536 — 서류철 버전마다 AI가 고른 카테고리를 남긴다. 등록 화면의 전문가 추천(#538)과 답변의 안내 목록(#537)이 쓴다.
-- 기존 데이터 전제: 이미 등록된 서류철에는 카테고리가 없다. 태깅을 켠 배포에서는 ETL이 문서의 현재 버전부터 붙인다.
-- 이관·중단 조건: 데이터 변경 없음. 새 표만 만든다. 되돌릴 때는 이 표만 지운다. 이전 버전 앱은 이 표를 쓰지 않고, 다시 올리면 새로 태깅한다.

set local lock_timeout = '10s';

-- 회차가 아니라 버전 단위다. 같은 파일을 다시 처리해도 카테고리는 같다. 키워드와 요약은 쓰는 곳이 없어 남기지 않는다.
-- 회사 id는 두지 않는다. 버전과 문서로 묶여 있다.
create table knw_doc_tag (
    ver_id     uuid         not null,
    -- null이면 아직 뽑지 못했다(실패). 맞는 카테고리가 없으면 UNCLASSIFIED다.
    ctg        varchar(64),
    -- 뽑을 때의 태깅 설정 지문(thr_doc_tag.tag_cnf와 같다). 지금 설정과 다르면 다시 뽑는다.
    tag_cnf    varchar(255) not null,
    att_cnt    integer      not null default 0,
    next_at    timestamptz  not null default now(),
    err        varchar(64),
    created_at timestamptz  not null default now(),
    updated_at timestamptz  not null default now(),
    primary key (ver_id),
    constraint fk_knw_doc_tag_ver foreign key (ver_id) references knw_doc_ver (id) on delete restrict,
    constraint knw_doc_tag_att_value check (att_cnt >= 0)
);
