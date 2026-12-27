# 쿠버네티스로 띄우기 — INSTALL.md에서 달라지는 곳만

`infra/docker-compose.yml`과 같은 구성을 Docker Desktop 쿠버네티스에 올린다. 모델 연결(`.env`의 `LLM_API_KEY`)·로그인 계정·접속 주소는 [INSTALL.md](INSTALL.md)와 같다. 여기에는 **달라지는 곳**만 적는다.

> **성격**: 로컬 개발·평가용이다. 대상은 **Docker Desktop의 쿠버네티스(kind 방식)** 뿐이다 — 스크립트가 컨텍스트가 `docker-desktop`이 아니면 중단한다. 운영 클러스터용 매니페스트가 아니다.

## 0. 준비물

| | 필요한 것 |
|---|---|
| 도커 | Docker Desktop + Settings → Kubernetes → **Enable Kubernetes** (kind 방식) |
| `kubectl` | Docker Desktop이 함께 설치한다. `kubectl config current-context`가 `docker-desktop`이어야 한다 |
| 메모리 | 핵심만 쓰면 WSL/Docker VM에 **8GB 이상**, 선택 구성까지 쓰면 **16GB 권장** (아래 표) |
| `.env` | `infra/.env`가 있어야 한다 — INSTALL.md 1단계 |

### Windows — WSL 메모리 늘리기

WSL2는 메모리를 **호스트 RAM의 약 50%**까지만 쓴다(`.wslconfig`가 없을 때). 선택 구성(`local-full`)까지 올리면 이 한도에서 모자랄 수 있다. 파드가 `Unknown`·`OOMKilled`로 죽거나 계속 재시작하면 한도를 늘린다.

`%UserProfile%\.wslconfig`를 만들거나 고친다.

```ini
[wsl2]
memory=16GB
swap=8GB
```

적용하려면 WSL을 내리고 Docker Desktop을 다시 시작한다. 올라와 있던 파드도 함께 재시작된다.

```powershell
wsl --shutdown
# Docker Desktop 재시작 후
wsl -d docker-desktop -e free -g     # Mem 이 16 으로 보이면 적용된 것
```

`memory`는 호스트 RAM에서 **최소 6~8GB는 남기게** 잡는다(호스트 RAM 24GB면 16GB가 적당). macOS는 Docker Desktop → Settings → Resources → Memory에서 같은 값을 올린다.

### 구성별 메모리

매니페스트에 적힌 파드별 메모리 요청(requests)·상한(limits)의 합이다. 실측으로는 선택 구성 전부를 올린 상태에서 WSL 안 사용량이 약 6GB였다.

| 구성 | 파드 | requests 합 | limits 합 |
|---|---|---|---|
| `local` | 9개 | 약 2.4GB | 약 6.1GB |
| `local-full` | 13개 (+casbin·elasticsearch·etl·searxng) | 약 4.5GB | 약 9.9GB |

여기에 쿠버네티스 자체(컨트롤 플레인·kubelet·CoreDNS 등)와 Docker Desktop VM이 쓰는 몫이 더해진다.

## 1. 이미지를 노드에 넣는다

쿠버네티스 노드는 별도 컨테이너라 `docker build`한 이미지가 자동으로 보이지 않는다. 먼저 넣는다. 처음에는 로컬 이미지 빌드 때문에 수 분 걸린다.

```bash
sh infra/k8s/scripts/load-images.sh --build         # macOS·Linux·Git Bash
```
```powershell
.\infra\k8s\scripts\load-images.ps1 -Build          # Windows PowerShell
```

`--build`를 빼면 docker에 이미 있는 이미지만 넣는다.

## 2. 올린다

```bash
sh infra/k8s/scripts/apply.sh              # 핵심 9개 서비스 (overlays/local)
sh infra/k8s/scripts/apply.sh local-full   # + searxng·casbin·elasticsearch·etl
```
```powershell
.\infra\k8s\scripts\apply.ps1              # 핵심만
.\infra\k8s\scripts\apply.ps1 -Overlay local-full
```

모든 파드가 준비되면 끝난다. 접속은 INSTALL.md 4단계와 같은 `http://localhost:3010`이다. 일부 선택 구성만 쓰려면 `infra/k8s/overlays/local-full`을 복사해 `components`에서 필요한 줄만 남긴다.

`kubectl apply -k`를 **직접 쓰지 않는다.** 설정 파일(`infra/config/`)과 `infra/.env`를 복사 없이 그대로 읽으려고 kustomize의 폴더 밖 읽기 제한을 끄는데, 스크립트가 그 옵션을 붙인다.

**모델 프리셋도 compose와 같다.** `.env`의 `LITELLM_CONFIG_FILE`(경로는 `infra/` 기준, 비우면 기본 프리셋)이 가리키는 파일을 스크립트가 읽어 LiteLLM 설정으로 올린다. 직접 만든 프리셋도 된다. 프리셋이 읽는 키·주소(`LLM_API_KEY`·`GEMINI_API_KEY`·`ANTHROPIC_API_KEY`·`OPENAI_API_KEY`·`OLLAMA_API_BASE`·`VLLM_API_BASE`)는 `.env`에서 그대로 받고, Ollama·vLLM 주소가 비어 있으면 호스트 PC(`host.docker.internal`)를 쓴다. 프리셋을 바꾸고 `apply`를 다시 하면 litellm만 다시 뜬다.

**빈 client secret은 무작위 값으로 채워 기동한다.** `.env`의 `KEYCLOAK_CLIENT_SECRET`·`KEYCLOAK_BFF_CLIENT_SECRET`이 비어 있으면 compose처럼 Keycloak이 무작위 값으로 채운 뒤 뜬다(#326). 이 경우 `kubectl -n ogjg logs deploy/keycloak`에 `[경고] … 무작위 값으로 채웠다`가 찍히며, 관리 콘솔에서 secret을 재발급해 `.env`에 넣어야 로그인·관리 조회가 된다.

상태는 이렇게 본다.

```bash
kubectl -n ogjg get pods
kubectl -n ogjg logs deploy/bff
```

## 3. 내린다

```bash
sh infra/k8s/scripts/apply.sh --down       # PowerShell: .\apply.ps1 -Down
```

네임스페이스 `ogjg`를 통째로 지운다. **볼륨(DB·문서)도 함께 지워진다** — compose의 `down -v`와 같다.

## 문서 검색용 임베딩 서버 연결 (선택)

방 문서 검색(근거 패널)은 OpenAI 호환 `/v1/embeddings`를 내는 임베딩 서버가 따로 있어야 한다. `.env`의 `EMBEDDING_URL`이 비어 있으면 문서는 "처리 대기"에 머문다(자세한 동작은 [INSTALL.md — 방 문서 검색 준비 켜기](INSTALL.md#방-문서-검색-준비-켜기-etl)). 이 절은 **`local-full` 구성**(elasticsearch·etl 포함)에서 호스트의 Ollama를 임베딩 서버로 쓰는 방법이다. 사내 서버가 있으면 그 주소를 넣으면 된다.

1. [Ollama](https://ollama.com/download)를 설치하고 모델을 받는다. `bge-m3`는 1024차원이라 검색 인덱스와 맞는다.

   ```bash
   ollama pull bge-m3
   ```

2. `infra/.env`를 고친다. 파드에서 호스트로는 `host.docker.internal`로 간다 — 호스트의 Ollama가 기본값(`127.0.0.1`)으로 떠 있어도 이 주소로 닿는다.

   ```dotenv
   EMBEDDING_URL=http://host.docker.internal:11434
   EMBEDDING_MODEL=bge-m3
   ```

3. 다시 적용한다. `.env`는 Secret으로 들어가므로 apply를 다시 해야 반영되고, 그러면 bff·etl이 자동으로 재시작된다.

   ```bash
   sh infra/k8s/scripts/apply.sh local-full
   ```

**✅ 성공**: `kubectl -n ogjg logs deploy/etl`에 `문서 처리 스레드 2개 시작(임베딩 http://host.docker.internal:11434 · 모델 bge-m3)`이 찍히고, 방에 올린 문서가 "처리 대기" → "처리 중" → "검색 준비 완료"로 바뀐다. 이미 올려 둔 "처리 대기" 문서도 이어서 처리한다. 4.5MB PDF 한 건은 CPU 임베딩으로 1분 안팎이었다(조각 742개).

색인된 조각 수는 다음으로 본다.

```bash
kubectl -n ogjg exec elasticsearch-0 -- curl -s localhost:9200/_cat/indices?h=index,docs.count
```

**⚠️ 모델을 계속 올려 둔다.** Ollama는 5분 동안 쓰지 않으면 모델을 내리고, 다음 호출 때 다시 올리느라 몇 초가 걸린다. 방 문서 검색의 질문 임베딩은 **5초 안에** 응답해야 해서(BFF 타임아웃), 이때 첫 질문이 `임베딩 호출 실패`(BFF 로그 `Timeout on blocking read`, `reason=BACKEND_ERROR`)로 근거 없이 답한다. 모델을 내리지 않게 한다.

```powershell
setx OLLAMA_KEEP_ALIVE -1        # 이후 Ollama를 완전히 종료했다가 다시 시작한다
ollama ps                        # UNTIL 이 Forever 면 적용된 것
```

`ollama ps`에 모델이 없으면 한 번 호출해 올린다: `ollama run bge-m3 ""` 또는 임베딩 요청 하나.

`문서 처리가 꺼져 있다`가 찍히면 `EMBEDDING_URL`이 비었거나 Secret이 갱신되지 않은 것이다(`apply.sh`를 다시 한다).

## 권한 기능 (`local-full`에서는 이미 켜져 있다)

`local-full`의 `casbin` 컴포넌트가 bff를 `SPRING_PROFILES_ACTIVE=prod,casbin`으로 바꾼다(compose의 `SPRING_PROFILE=prod,casbin`과 같다). 그래서 `.env`를 고칠 필요가 없고, 켜지 않는 쪽은 `local`이다. 기능 설명은 [INSTALL.md — 권한 기능 켜기](INSTALL.md#권한-기능-켜기)와 같다.

시험 계정(`demo1`~`demo7`)을 만들고 casbin이 사람 속성을 다시 적재하게 한다. 이 스크립트는 Node.js가 필요한데, 없으면 일회용 컨테이너로 돌린다(저장소 루트에서, Git Bash는 `MSYS_NO_PATHCONV=1`을 앞에 붙인다).

```bash
docker run --rm -v "$(pwd):/repo:ro" -e KEYCLOAK_URL=http://host.docker.internal:8081 \
  node:22-alpine node /repo/scripts/casbin-demo-accounts.mjs

kubectl -n ogjg rollout restart deploy/casbin deploy/bff
```

**✅ 성공**: `kubectl -n ogjg logs deploy/bff`에 `사람 속성 적재: 7명, 건너뜀 []`이 찍힌다. 건너뛴 계정이 있으면 계정을 만든 뒤 위 재시작을 다시 한다.

`workspace-setup.yml`·`members.csv`를 고친 뒤에도 같은 재시작으로 반영한다(k8s에서는 설정 파일이 ConfigMap으로 들어가므로 `apply.sh`를 다시 해야 한다).

회사 지침 파일(`agent-instructions.yml`)도 같은 ConfigMap으로 들어간다. 채웠으면 `apply.sh`를 다시 하고 bff를 재시작한다. 지침 이력이 DB에 하나도 없을 때 한 번만 들여온다([INSTALL.md](INSTALL.md#회사-지침-넣기)).

화면에서 이렇게 보이면 정상이다(비밀번호는 계정 이름과 같다).

| 계정 | 팀·직급 | 협업 채널 / 권한 메뉴 |
|---|---|---|
| `appuser` | free | 감사 조회·플랫폼 관리만 (Workspace 관리는 없다) |
| `demo1` | hr·TL | Common·인사팀·인사팀 관리자방·전사 공지방·팀장방 / Workspace 관리·감사 조회 |
| `demo4` | hr·S | Common·인사팀·전사 공지방 (관리자방·팀장방은 직급이 모자라 안 보인다) |
| `demo7` | 미배정 | 채팅을 쓸 수 없다 |

> **참고**: `hr` 팀 전체에 인사팀 노드의 `ADMIN` 부여가 걸려 있어서, 직급과 상관없이 인사팀이면 Workspace 관리가 보인다(방 접근만 직급으로 걸러진다).

## 문제 해결

- **파드가 `Unknown`·`OOMKilled`이거나 계속 재시작한다** — 위 [WSL 메모리](#windows--wsl-메모리-늘리기)를 늘린다.
- **`ImagePullBackOff`·`ErrImageNeverPull`** — 1단계(이미지 넣기)를 하지 않았다.
- **문서가 "처리 대기"에서 움직이지 않는다** — 임베딩 서버가 연결되지 않았다. 위 [임베딩 서버 연결](#문서-검색용-임베딩-서버-연결-선택)을 한다.
- **문서를 고정했는데 가끔 근거 없이 답한다** — BFF 로그에 `방 문서 검색을 끝내지 못했다 … BACKEND_ERROR`가 있으면 임베딩 서버가 5초 안에 답하지 못한 것이다. Ollama를 쓴다면 위 "모델을 계속 올려 둔다"를 한다.
- **`searxng`가 기동하지 않는다** — `.env`의 `SEARXNG_SECRET`이 비어 있다. `openssl rand -hex 32` 같은 임의 문자열을 넣는다.
- **`[중단] 현재 kubectl 컨텍스트가 …`** — 다른 클러스터를 건드리지 않도록 `docker-desktop`에서만 동작한다. `kubectl config use-context docker-desktop`.
