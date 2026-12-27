-- 04·DATA: 고객사가 AI 전문가에 덧붙이는 지침(#534). 공통 칸과 전문가별 칸을 회사별로 저장하고, 저장할 때마다 이력을 남긴다.
-- 기존 데이터 전제: 없다(새 테이블).
-- 이관·중단 조건: 없다.

-- 지침 칸(회사 + 전문가 키). id는 버전이 바뀌어도 같아서 지식 변경 기록(knw_adt.trg_id)이 가리킨다. 저장할 때 이 행을 잠가 버전 번호를 매긴다.
-- agn_key는 'common'(공통 칸)이나 전문가 키('fin')다. 전문가가 늘 수 있어 값 목록을 제약으로 묶지 않는다.
create table agn_ins (
    id      uuid        not null,
    tnn_id  uuid        not null,
    agn_key varchar(32) not null,
    primary key (id),
    constraint fk_agn_ins_tnn foreign key (tnn_id) references tnn (id) on delete restrict,
    constraint uq_agn_ins_key unique (tnn_id, agn_key)
);

-- 저장할 때마다 한 줄. ver가 가장 큰 줄이 지금 쓰는 지침이다. 비우면 빈 글로 한 줄이 남아, 설치 파일에서 다시 들여오지 않는다.
-- content의 글자 수 상한은 자바(AgentInstructionStore)만 본다. CHECK에 걸리면 PostgreSQL 오류 문구에 지침 본문이 실린다.
create table agn_ins_ver (
    agn_ins_id  uuid        not null,
    ver         integer     not null,
    content     text        not null,
    -- 저장 시점의 전문가 기본판 버전(본문 SHA-256). 공통 칸은 기본판이 없어 null이다.
    base_ver    varchar(64),
    -- 저장한 사람. 시스템이 들여왔으면 null이다(출처는 knw_adt.src_kind).
    act_user_id uuid,
    created_at  timestamptz not null default now(),
    primary key (agn_ins_id, ver),
    constraint fk_agn_ins_ver_ins foreign key (agn_ins_id) references agn_ins (id) on delete restrict,
    constraint fk_agn_ins_ver_actor foreign key (act_user_id) references app_user (id) on delete restrict,
    constraint agn_ins_ver_start check (ver > 0)
);
