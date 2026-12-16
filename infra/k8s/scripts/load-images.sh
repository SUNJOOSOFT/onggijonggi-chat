#!/bin/sh
#
# docker 에 있는 이미지를 Docker Desktop 쿠버네티스(kind 방식) 노드로 옮긴다.
#
# Docker Desktop 의 쿠버네티스 노드는 별도 컨테이너라 `docker build` 로 만든 이미지가 자동으로
# 보이지 않는다. 그래서 로컬에서 빌드하는 이미지(:local)는 이 스크립트로 노드에 넣어야 한다.
# docker 에 이미 있는 외부 이미지(postgres·keycloak 등)도 함께 넣어 노드가 다시 받지 않게 한다.
# docker 에 없는 외부 이미지는 건너뛴다 — 클러스터가 직접 받는다.
#
# 이미지 목록은 docker-compose.yml 에서 읽는다(`docker compose config --images`) — 매니페스트의
# 이미지 이름은 compose 와 같아야 한다.
#
# 사용:  sh load-images.sh            # docker 에 있는 이미지를 넣는다
#        sh load-images.sh --build    # 로컬 이미지(:local)를 먼저 빌드한 뒤 넣는다 (처음엔 수 분 걸린다)

set -eu

build=0
for a in "$@"; do
    case "$a" in
        --build) build=1 ;;
        *) echo "[실패] 알 수 없는 인자: $a" >&2; exit 1 ;;
    esac
done

scriptDir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
infraDir=$(CDPATH= cd -- "$scriptDir/../.." && pwd)
compose="$infraDir/docker-compose.yml"

ctx=$(kubectl config current-context 2>/dev/null || true)
if [ "$ctx" != "docker-desktop" ]; then
    echo "[중단] 현재 kubectl 컨텍스트가 '$ctx' 입니다. Docker Desktop 쿠버네티스(docker-desktop)에서만 쓴다." >&2
    echo "       Docker Desktop 설정 → Kubernetes → Enable Kubernetes 를 켜고 'kubectl config use-context docker-desktop' 을 한다." >&2
    exit 1
fi

node=$(kubectl get nodes -o jsonpath='{.items[0].metadata.name}')
if ! docker inspect "$node" >/dev/null 2>&1; then
    echo "[중단] 노드 컨테이너 '$node' 를 docker 에서 찾지 못했다. Docker Desktop 의 Kubernetes 가 kind 방식인지 확인한다." >&2
    exit 1
fi

if [ "$build" = 1 ]; then
    echo "[빌드] 로컬 이미지를 빌드한다 (bff·nextjs·document-worker·etl·elasticsearch)"
    docker compose -f "$compose" --profile '*' build bff nextjs document-worker etl elasticsearch
fi

images=$(docker compose -f "$compose" --profile '*' config --images 2>/dev/null | sort -u | grep -v '^caddy:' || true)
if [ -z "$images" ]; then
    echo "[실패] docker-compose.yml 에서 이미지 목록을 읽지 못했다." >&2
    exit 1
fi

missing=0
for img in $images; do
    if ! docker image inspect "$img" >/dev/null 2>&1; then
        case "$img" in
            *:local)
                echo "[없음] $img — 로컬 빌드 이미지다. --build 로 먼저 빌드한다." >&2
                missing=1 ;;
            *)
                echo "[건너뜀] $img — docker 에 없다. 클러스터가 직접 받는다." ;;
        esac
        continue
    fi
    echo "[로드] $img"
    # containerd 이미지 저장소에서는 멀티 플랫폼 인덱스 때문에 플랫폼을 지정하지 않으면 가져오기가 실패한다.
    if ! docker save --platform linux/amd64 "$img" | docker exec -i "$node" ctr -n k8s.io images import - >/dev/null; then
        docker save "$img" | docker exec -i "$node" ctr -n k8s.io images import - >/dev/null
    fi
done

[ "$missing" = 0 ] || { echo "[주의] 빌드되지 않은 :local 이미지가 있어 해당 서비스는 기동하지 못한다." >&2; exit 1; }
echo "[완료] 이미지를 노드($node)에 넣었다."
