# infra — 오케스트레이션·공유 설정

서비스 조립/실행 인프라 산출물. (각 서비스 Dockerfile은 해당 서비스 디렉터리가 소유)
- `docker-compose.yml` — postgres·keycloak·litellm·bff·nextjs·document-worker·seaweedfs(master·volume·filer) 9개 서비스 조립. caddy(`profiles: [caddy]`)·casbin(`profiles: [casbin]`, 권한 판정 서버)·elasticsearch와 etl(`profiles: [elasticsearch]`, RAG 검색·방 문서 처리)·searxng(`profiles: [searxng]`, 웹 검색 공급자 — 기본은 DuckDuckGo라 끄고 둬도 된다)은 기본 `up`에 포함되지 않는다. 프로젝트(그룹) 이름은 `name: ogjg-chat`으로 고정 — 볼륨·네트워크도 이 접두사를 쓴다(`ogjg-chat_postgres-data` 등)
- `.env.example` — 환경변수 템플릿. **바로 도는 고정 자격증명이 채워져 있다**(`appuser`/`appuser`, `admin`/`admin`, 토큰 5개) — 공개된 값이니 시험용으로만. 접속 주소까지 채워져 있어 `.env`로 복사하면 그대로 돈다 — 채울 곳은 `LLM_API_KEY` 한 줄뿐이고 파일 맨 위에 있다(실제 `.env`는 커밋 금지). **처음 쓰는 사람이 읽는 파일이라 일부러 짧게 유지한다** — 설명을 늘려야 하면 INSTALL.md로 보낸다
- `.env.multi.example` · `.env.ollama.example` · `.env.vllm.example` — 모델 구성별 템플릿. 네 벌 모두 같은 구조이고 **여는 모델과 채울 곳만 다르다**(공통 꼬리 30줄은 동일) — 공통 부분을 고칠 일이 생기면 네 벌을 함께 고친다. 각각 `LITELLM_CONFIG_FILE`로 짝이 되는 `config/litellm_config*.yaml`을 가리킨다
- `utils/init-env.ps1`(Windows) · `utils/init-env.sh`(macOS·Linux) — 자격증명을 직접 정하고 싶을 때 쓰는 `.env` 생성 스크립트. **기본 설치 절차에는 쓰이지 않는다** — `.env.example`을 복사하면 그대로 돌기 때문이다. 비밀번호 2개만 입력받고 나머지 6개는 무작위로 채운다(사용자명·URL은 그대로 둔다). 두 스크립트의 결과는 무작위값을 빼면 동일하다
- `scripts/usecase-seed.mjs` — 시연용 협업방을 넣는 스크립트. `node infra/scripts/usecase-seed.mjs import usecase1`이 `scripts/usecase1/`(HR 근로기준법 대응 시나리오: 요약→상충 확인→개정안→승인→변경본)을 넣고, 방 주소·로그인 계정·대화 순서를 출력한다. 먼저 스택을 띄우고 `node scripts/casbin-demo-accounts.mjs` → `docker restart infra-casbin`을 한 번 실행해 둔다. ES 색인은 담지 않는다
- `Caddyfile` — 리버스 프록시 라우팅 규칙. caddy 프로필을 쓸 때만 읽힌다
- `config/init-db.sql` — PostgreSQL 초기화
- `elasticsearch/Dockerfile` — 한국어 형태소 분석기 nori를 넣은 Elasticsearch 이미지
- `config/litellm_config*.yaml` — LiteLLM 모델 라우팅. **프리셋 파일들이다** — 기본은 `litellm_config.yaml`(Gemini 하나)이고, `_multi`(공급자 셋)·`_ollama`·`_vllm`로 갈아끼운다. 고르는 곳은 `.env`의 `LITELLM_CONFIG_FILE`이라 추적 파일을 고칠 일이 없다(저장소 밖 절대경로도 된다)
- `config/realm-app.json` — Keycloak realm·client·역할·계정 최초 기동 시 자동 임포트
- `config/workspace-setup.default.yml` — 기본 조직 구조. 고객사(`ogjg`) 하나만 만든다. 모든 대화가 놓일 곳이 있어야 해서 권한 기능을 켜지 않은 기본 배포도 bff가 기동 때 읽는다. `casbin` 프로필을 켜지 않으면 이 파일을 읽는다.
- `config/workspace-setup.yml` — 조직 구조(고객사·팀·워크스페이스·팀 규칙·직급 규칙). `SPRING_PROFILE=prod,casbin`으로 권한 기능을 켜면 이 파일을 읽는다(두 파일 모두 bff에 읽기 전용으로 마운트된다). 구조를 바꿀 때는 `reconcile.dpl_id`를 새 값으로 바꾼다(같은 값은 한 번만 적용된다)
- `config/agent-instructions.yml` — 회사 지침(공통 · SOL · FIN · LAW 칸). 그 회사의 지침 이력이 DB에 없을 때 bff가 뜨면서 한 번만 들여온다. 저장소의 파일은 네 칸이 비어 있어 아무것도 들여오지 않는다. 쓰는 법은 루트 [`INSTALL.md`](../INSTALL.md)의 「회사 지침 넣기」에 있다
- `config/members/members.csv` — 사람의 팀·직급(`username,team,rank`). 시험 계정 `demo1`~`demo6`과 테스트 계정 `appuser`가 적혀 있다. `casbin` 프로필에서 bff가 읽어 casbin-server에 적재한다 — 우리 DB에는 두지 않는다. 폴더째 bff에 읽기 전용으로 마운트되고, 고친 뒤 casbin을 재시작하면 반영된다

서비스끼리는 compose가 만드는 `app-net`(bridge)으로 통신한다. `proxy-net`(`external: true`)은 **caddy 프로필에만** 걸려 있다 — 다른 compose 스택을 이 caddy 뒤에 붙이기 위한 공용 네트워크라, caddy를 켤 때만 `docker network create proxy-net`이 한 번 필요하다.
브라우저가 보는 공개 주소와 컨테이너끼리 쓰는 내부 주소는 분리돼 있다 — nextjs는 Keycloak을 `KEYCLOAK_INTERNAL_ISSUER`(`http://keycloak:8080`), BFF를 `BFF_INTERNAL_URL`(`http://bff:8090`)로 부른다. 덕분에 `.env`의 공개 주소를 `localhost`로 둬도 서버 쪽 호출이 깨지지 않는다.
casbin 서비스는 인증이 없는 gRPC라 호스트 포트를 열지 않고 `app-net` 안에서 bff만 부른다(`casbin:50051`). 규칙뿐 아니라 사람의 팀·직급도 들고 있으므로 포트를 열지 않는다. 켜는 법은 루트 [`INSTALL.md`](../INSTALL.md)의 「권한 기능 켜기」에 있다.
elasticsearch는 인증·TLS를 끈 채라 호스트의 `127.0.0.1:9200`에만 열린다. 켜려면 `.env`에 `COMPOSE_PROFILES=elasticsearch`(다른 프로필과 함께면 쉼표로 잇는다)를 넣고, 힙은 `ES_HEAP`(기본 `1g`)으로 정한다. 같은 프로필로 방 문서 ETL 워커(`etl`)도 뜬다 — 포트를 열지 않고, 스키마를 만드는 bff가 뜬 뒤 시작하며, `EMBEDDING_URL`이 비면 문서를 처리하지 않는다. 켜는 법은 루트 [`INSTALL.md`](../INSTALL.md)의 「방 문서 검색 준비 켜기」에 있다.
`caddy-local-root.crt`만 커밋되지 않는다 — caddy 프로필을 켤 때 인증서를 추출해 만든다(브라우저 신뢰 등록용).

전체 스택 기동 절차는 루트 [`INSTALL.md`](../INSTALL.md), 기본 말고 다른 모델 구성은 [`INSTALL_models.md`](../INSTALL_models.md), 리버스 프록시·HTTPS 구성은 [`INSTALL_r-proxy.md`](../INSTALL_r-proxy.md) 참조.
dev 서버 자동 배포(CD)가 러너 대기로 멈췄을 때는 [`CD_RUNNER.md`](CD_RUNNER.md) 참조.