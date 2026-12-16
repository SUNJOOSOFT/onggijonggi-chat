# 쿠버네티스에 올리거나 내린다 (Docker Desktop 쿠버네티스 전용). (Windows용 — macOS·Linux는 apply.sh)
#
# 설정 파일(infra/config/)과 자격증명(infra/.env)을 복사하지 않고 그대로 읽으므로 kustomize 의
# 폴더 밖 읽기 제한을 끄고 적용한다. 그래서 `kubectl apply -k` 를 직접 쓰지 않고 이 스크립트로 한다.
#
# 사용:  .\apply.ps1                 # overlays/local - 핵심 서비스만
#        .\apply.ps1 local-full      # overlays/local-full - searxng·casbin·elasticsearch 까지
#        .\apply.ps1 -Down           # 네임스페이스(ogjg)를 지운다 - 볼륨(DB·문서)도 함께 지워진다
#
# 이미지는 먼저 load-images.ps1 로 노드에 넣어 둔다.

param(
    [string]$Overlay = 'local',
    [switch]$Down
)

# 네이티브 명령의 stderr 를 오류로 올리지 않는다(PowerShell 5.1) - 종료 코드를 직접 확인한다.
$ErrorActionPreference = 'Continue'
$k8sDir = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$envFile = Join-Path $k8sDir '..\.env'

$ctx = (kubectl config current-context 2>$null)
if ($ctx -ne 'docker-desktop') {
    Write-Host "[중단] 현재 kubectl 컨텍스트가 '$ctx' 입니다. 다른 클러스터를 건드리지 않도록 docker-desktop 에서만 쓴다."
    exit 1
}

if ($Down) {
    Write-Host '[삭제] 네임스페이스 ogjg 를 지운다 (볼륨 포함)'
    kubectl delete namespace ogjg --ignore-not-found
    exit 0
}

$overlayDir = Join-Path $k8sDir "overlays\$Overlay"
if (-not (Test-Path $overlayDir)) {
    $names = (Get-ChildItem (Join-Path $k8sDir 'overlays') -Directory).Name -join ' '
    Write-Host "[실패] overlays/$Overlay 가 없다. 쓸 수 있는 구성: $names"
    exit 1
}
if (-not (Test-Path $envFile)) {
    Write-Host '[중단] infra/.env 가 없다. INSTALL.md 1단계(.env 만들기)를 먼저 한다.'
    exit 1
}
if ($Overlay -eq 'local-full' -and (Select-String -Path $envFile -Pattern '^SEARXNG_SECRET=$' -Quiet)) {
    Write-Host '[주의] .env 의 SEARXNG_SECRET 이 비어 있어 searxng 가 기동하지 못한다. 임의 문자열을 넣는다.'
}

# 모델 프리셋(LiteLLM 설정). compose 가 .env 의 LITELLM_CONFIG_FILE 이 가리키는 파일을 그대로 마운트하는 것과 같게, 그 파일로 ConfigMap 을 만든다.
# 경로는 compose 처럼 infra/ 기준이고, 없으면 기본 프리셋이다. kustomize 의 파일 목록으로는 .env 의 값을 따를 수 없어 여기서 만든다.
$infraDir = Split-Path $k8sDir -Parent
$litellmCfg = ''
$line = Get-Content -Path $envFile -Encoding utf8 | Where-Object { $_ -match '^LITELLM_CONFIG_FILE=' } | Select-Object -Last 1
if ($line) { $litellmCfg = ($line -replace '^LITELLM_CONFIG_FILE=', '').Trim().Trim('"').Trim("'") }
if (-not $litellmCfg) { $litellmCfg = './config/litellm_config.yaml' }
if ([System.IO.Path]::IsPathRooted($litellmCfg)) { $litellmPath = $litellmCfg } else { $litellmPath = Join-Path $infraDir $litellmCfg }
if (-not (Test-Path $litellmPath -PathType Leaf)) {
    Write-Host "[중단] .env 의 LITELLM_CONFIG_FILE 이 가리키는 파일이 없다: $litellmPath"
    exit 1
}
Write-Host "[모델 프리셋] $litellmCfg"

# 한글 경로·UTF-8 출력이 깨지지 않게 파일로 받아 적용한다.
$tmp = New-TemporaryFile
try {
    kubectl create namespace ogjg --dry-run=client -o yaml | Out-File -FilePath $tmp -Encoding utf8
    kubectl apply -f $tmp | Out-Null
    $before = (kubectl -n ogjg get configmap litellm-config -o jsonpath='{.metadata.resourceVersion}' 2>$null)
    kubectl -n ogjg create configmap litellm-config "--from-file=litellm_config.yaml=$litellmPath" --dry-run=client -o yaml | Out-File -FilePath $tmp -Encoding utf8
    if ($LASTEXITCODE -ne 0) { Write-Host '[실패] 모델 프리셋 ConfigMap 을 만들지 못했다.'; exit 1 }
    kubectl apply -f $tmp
    if ($LASTEXITCODE -ne 0) { Write-Host '[실패] 모델 프리셋을 적용하지 못했다.'; exit 1 }
    $after = (kubectl -n ogjg get configmap litellm-config -o jsonpath='{.metadata.resourceVersion}')

    kubectl kustomize --load-restrictor LoadRestrictionsNone $overlayDir | Out-File -FilePath $tmp -Encoding utf8
    if ($LASTEXITCODE -ne 0) { Write-Host '[실패] 매니페스트를 만들지 못했다.'; exit 1 }
    kubectl apply -f $tmp
    if ($LASTEXITCODE -ne 0) { Write-Host '[실패] 적용하지 못했다.'; exit 1 }
} finally {
    Remove-Item $tmp -Force -ErrorAction SilentlyContinue
}

# 프리셋이 바뀌었으면 litellm 이 새 설정을 읽게 다시 띄운다(ConfigMap 이 바뀌어도 파드는 저절로 다시 뜨지 않는다).
if ($before -and ($before -ne $after)) {
    Write-Host '[모델 프리셋] 바뀌어서 litellm 을 다시 띄운다'
    kubectl -n ogjg rollout restart deployment/litellm
}

Write-Host '[대기] 서비스가 준비되기를 기다린다 (처음엔 수 분 걸린다)'
foreach ($kind in 'deployment', 'statefulset') {
    foreach ($r in (kubectl -n ogjg get $kind -o name)) {
        kubectl -n ogjg rollout status $r --timeout=600s
        if ($LASTEXITCODE -ne 0) { Write-Host "[실패] $r 가 준비되지 않았다. kubectl -n ogjg describe $r / logs 로 원인을 본다."; exit 1 }
    }
}

Write-Host '[완료] http://localhost:3010 (로그인 계정은 infra/.env 의 APP_USER / APP_USER_PASSWORD)'
exit 0
