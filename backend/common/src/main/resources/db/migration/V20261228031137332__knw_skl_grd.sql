-- 04·DATA
-- 변경 이유: #540 — 조직 스킬에도 서류철(#545)과 같은 보안 등급을 매기고, 협업방에서 만든 스킬 초안(DRAFT)을 어느 답변이 만들었는지 남긴다.
-- 기존 데이터 전제: 이미 만든 스킬에는 등급이 없다. COMMON에 있으면 관리자가 고를 때까지 쓰이지 않고, 다른 노드에서는 그대로 쓰인다.
--   태깅을 켠 배포에서는 ETL이 초안이 아닌 스킬의 현재 버전을 모두 한 번 판정한다.
-- 이관·중단 조건: 데이터 변경 없음. 되돌릴 때는 칸과 새 표를 지운다(고른 등급이 사라진다). 이전 버전 앱은 이 칸을 쓰지 않아, 칸을 둔 채 앱만 되돌려도 된다.

set local lock_timeout = '10s';

-- hmn_grd, chc_grd, chc_ver: knw_doc의 같은 칸과 뜻이 같다. chc_ver는 낮출 때 확인한 버전(knw_skl_ver.ver)이다.
-- drf_grd: 초안을 만든 답변이 물려받은 등급. 승인하는 관리자에게 추천으로만 보인다. 방에서 만들지 않은 스킬은 null이다.
-- ans_msg_id: 초안을 만든 답변. 답변 아래 확인 문구를 다시 그릴 때 찾는다. 방이 지워져도 스킬은 남으므로 src_thr_id처럼 FK를 두지 않는다.
alter table knw_skl
    add column hmn_grd varchar(16),
    add column hmn_grd_user_id uuid references app_user (id) on delete restrict,
    add column chc_grd varchar(16),
    add column chc_ver integer,
    add column drf_grd varchar(16),
    add column ans_msg_id uuid;
alter table knw_skl add constraint fk_knw_skl_chc_ver
    foreign key (id, chc_ver) references knw_skl_ver (skl_id, ver);
alter table knw_skl add constraint ck_knw_skl_hmn_grd check (
    (hmn_grd is null or hmn_grd in ('NORMAL', 'INTERNAL', 'SECRET'))
    and (hmn_grd is null) = (hmn_grd_user_id is null)
    and (chc_grd is null) = (chc_ver is null)
    and (chc_grd is null or (hmn_grd is not null
        and (hmn_grd, chc_grd) in (('NORMAL', 'INTERNAL'), ('NORMAL', 'SECRET'), ('INTERNAL', 'SECRET')))));
alter table knw_skl add constraint ck_knw_skl_drf_grd check (drf_grd is null or drf_grd in ('NORMAL', 'INTERNAL', 'SECRET'));
-- 한 답변은 초안을 하나만 만든다.
create unique index uq_knw_skl_ans_msg on knw_skl (ans_msg_id) where ans_msg_id is not null;
-- 방마다 기다리는 초안의 수를 센다.
create index ix_knw_skl_drf on knw_skl (src_thr_id) where status = 'DRAFT';

-- 버전마다 AI가 판정한 등급. 칸의 뜻은 knw_doc_tag와 같다. 카테고리는 쓰는 곳이 없어 두지 않는다. 그 버전을 읽은 답변의 등급을 나중에
-- 이 값으로 정하므로, 새 버전이 나오거나 스킬을 지워도 남긴다.
create table knw_skl_tag (
    skl_id     uuid         not null,
    ver        integer      not null,
    grd        varchar(16),
    grd_rsn    varchar(200),
    tag_cnf    varchar(255) not null,
    att_cnt    integer      not null default 0,
    next_at    timestamptz  not null default now(),
    err        varchar(64),
    created_at timestamptz  not null default now(),
    updated_at timestamptz  not null default now(),
    primary key (skl_id, ver),
    constraint fk_knw_skl_tag_ver foreign key (skl_id, ver) references knw_skl_ver (skl_id, ver) on delete restrict,
    constraint knw_skl_tag_att_value check (att_cnt >= 0),
    constraint ck_knw_skl_tag_grd check (
        (grd is null or grd in ('NORMAL', 'INTERNAL', 'SECRET')) and (grd_rsn is null or grd is not null))
);
