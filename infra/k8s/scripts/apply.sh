#!/bin/sh
#
# 쿠버네티스에 올리거나 내린다 (Docker Desktop 쿠버네티스 전용).
#
# 설정 파일(infra/config/)과 자격증명(infra/.env)을 복사하지 않고 그대로 읽으므로 kustomize 의
# 폴더 밖 읽기 제한을 끄고 적용한다. 그래서 `kubectl apply -k` 를 직접 쓰지 않고 이 스크립트로 한다.
#
# 사용:  sh apply.sh                 # overlays/local — 핵심 서비스만
#        sh apply.sh local-full      # overlays/local-full — searxng·casbin·elasticsearch 까지
#        sh apply.sh --down          # 네임스페이스(ogjg)를 지운다 — 볼륨(DB·문서)도 함께 지워진다
#
# 이미지는 먼저 load-images.sh 로 노드에 넣어 둔다.

set -eu

overlay=local
down=0
for a in "$@"; do
    case "$a" in
        --down) down=1 ;;
        -*) echo "[실패] 알 수 없는 인자: $a" >&2; exit 1 ;;
        *) overlay=$a ;;
    esac
done

scriptDir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
k8sDir=$(dirname -- "$scriptDir")
envFile="$k8sDir/../.env"

ctx=$(kubectl config current-context 2>/dev/null || true)
if [ "$ctx" != "docker-desktop" ]; then
    echo "[중단] 현재 kubectl 컨텍스트가 '$ctx' 입니다. 다른 클러스터를 건드리지 않도록 docker-desktop 에서만 쓴다." >&2
    exit 1
fi

if [ "$down" = 1 ]; then
    echo "[삭제] 네임스페이스 ogjg 를 지운다 (볼륨 포함)"
    kubectl delete namespace ogjg --ignore-not-found
    exit 0
fi

if [ ! -d "$k8sDir/overlays/$overlay" ]; then
    echo "[실패] overlays/$overlay 가 없다. 쓸 수 있는 구성: $(ls "$k8sDir/overlays" | tr '\n' ' ')" >&2
    exit 1
fi
if [ ! -f "$envFile" ]; then
    echo "[중단] infra/.env 가 없다. INSTALL.md 1단계(.env 만들기)를 먼저 한다." >&2
    exit 1
fi
if [ "$overlay" = local-full ] && grep -q '^SEARXNG_SECRET=$' "$envFile"; then
    echo "[주의] .env 의 SEARXNG_SECRET 이 비어 있어 searxng 가 기동하지 못한다. 임의 문자열을 넣는다(예: openssl rand -hex 32)." >&2
fi

# 모델 프리셋(LiteLLM 설정). compose 가 .env 의 LITELLM_CONFIG_FILE 이 가리키는 파일을 그대로 마운트하는 것과 같게, 그 파일로 ConfigMap 을 만든다.
# 경로는 compose 처럼 infra/ 기준이고, 없으면 기본 프리셋이다. kustomize 의 파일 목록으로는 .env 의 값을 따를 수 없어 여기서 만든다.
infraDir=$(dirname -- "$k8sDir")
litellmCfg=$(grep -E '^LITELLM_CONFIG_FILE=' "$envFile" | tail -1 | cut -d= -f2- | tr -d '\r' | sed -e "s/^[\"']//" -e "s/[\"']\$//")
[ -n "$litellmCfg" ] || litellmCfg=./config/litellm_config.yaml
case "$litellmCfg" in
    /*|[A-Za-z]:*) litellmPath=$litellmCfg ;;
    *) litellmPath="$infraDir/$litellmCfg" ;;
esac
if [ ! -f "$litellmPath" ]; then
    echo "[중단] .env 의 LITELLM_CONFIG_FILE 이 가리키는 파일이 없다: $litellmPath" >&2
    exit 1
fi
echo "[모델 프리셋] $litellmCfg"
kubectl create namespace ogjg --dry-run=client -o yaml | kubectl apply -f -
before=$(kubectl -n ogjg get configmap litellm-config -o jsonpath='{.metadata.resourceVersion}' 2>/dev/null || true)
kubectl -n ogjg create configmap litellm-config --from-file=litellm_config.yaml="$litellmPath" --dry-run=client -o yaml | kubectl apply -f -
after=$(kubectl -n ogjg get configmap litellm-config -o jsonpath='{.metadata.resourceVersion}')

kubectl kustomize --load-restrictor LoadRestrictionsNone "$k8sDir/overlays/$overlay" | kubectl apply -f -

# 프리셋이 바뀌었으면 litellm 이 새 설정을 읽게 다시 띄운다(ConfigMap 이 바뀌어도 파드는 저절로 다시 뜨지 않는다).
if [ -n "$before" ] && [ "$before" != "$after" ] && kubectl -n ogjg get deployment litellm >/dev/null 2>&1; then
    echo "[모델 프리셋] 바뀌어서 litellm 을 다시 띄운다"
    kubectl -n ogjg rollout restart deployment/litellm
fi

echo "[대기] 서비스가 준비되기를 기다린다 (처음엔 수 분 걸린다)"
for kind in deployment statefulset; do
    for r in $(kubectl -n ogjg get "$kind" -o name); do
        kubectl -n ogjg rollout status "$r" --timeout=600s
    done
done

echo "[완료] http://localhost:3010 (로그인 계정은 infra/.env 의 APP_USER / APP_USER_PASSWORD)"
