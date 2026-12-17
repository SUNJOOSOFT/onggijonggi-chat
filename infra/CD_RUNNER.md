# CD 러너 복구

`dev`에 머지하면 dev 서버에 자동 배포하는 CD([`cd.yml`](../.github/workflows/cd.yml))는 서버에서 도는 GitHub Actions 러너가 실행한다. 러너가 멈추면 CD가 실패하지 않고 `queued`로 계속 기다린다. 이 문서는 그때 러너를 되살리는 방법이다.

명령은 모두 **dev 서버에 배포 계정으로 접속해서** 실행한다. 저장소가 공개라 서버 주소와 토큰은 여기에 적지 않는다.

## 구성

| 항목 | 값 |
|---|---|
| 컨테이너 | `gh-runner-dev-server` |
| 라벨 | `self-hosted`, `dev-server` (`cd.yml`의 `runs-on`과 같아야 한다) |
| 등록 정보 | 서버의 `/home/ogjg/gh-runner-data` |

- **컨테이너로 돌리는 이유**: dev 서버가 CentOS 7이라 러너를 호스트에 직접 설치하면 라이브러리 버전이 낮아 실행되지 않는다.
- **등록 정보를 서버에 두는 이유**: 등록 토큰은 1시간만 쓸 수 있다. 저장해 두지 않으면 컨테이너가 다시 켜질 때마다 만료된 토큰으로 새로 등록하려다 실패한다. 2026-10-23에 러너가 자동 업데이트로 재시작하면서 이렇게 멈췄다.
- **`./run.sh`로 실행하는 이유**: 러너가 스스로 업데이트하는 동안 컨테이너가 꺼지지 않고, 업데이트가 끝나면 이어서 돈다.

`/home/ogjg/gh-runner-data`에는 러너의 인증 정보가 있다. 지우거나 다른 곳에 올리지 않는다.

## 1. 상태 확인

```bash
docker ps -a --filter name=gh-runner-dev-server
docker logs --tail 40 gh-runner-dev-server
```

| 보이는 것 | 할 일 |
|---|---|
| `Up`이고 로그 끝이 `Listening for Jobs`, `Running job`, `Job … completed` 중 하나 | 정상이다. CD가 승인 대기인지 Actions 탭에서 확인한다 |
| `Runner update in progress` | 업데이트 중이다. 몇 분 뒤 다시 본다 |
| `Exited` | [2. 다시 켜기](#2-다시-켜기) |
| 컨테이너가 없음 | [3. 컨테이너 다시 만들기](#3-컨테이너-다시-만들기) |
| `Restarting`이 이어지고 로그에 등록·인증 오류가 있음 | [4. 다시 등록하기](#4-다시-등록하기) |

## 2. 다시 켜기

```bash
docker start gh-runner-dev-server
```

토큰은 필요 없다. 30초쯤 뒤 1번으로 다시 확인한다. 러너가 켜지면 기다리던 CD가 이어서 돈다.

## 3. 컨테이너 다시 만들기

등록 정보 폴더가 남아 있으면 토큰 없이 만들 수 있다.

```bash
docker run -d --name gh-runner-dev-server \
  --restart unless-stopped \
  -e RUNNER_NAME=dev-server-runner \
  -e LABELS=self-hosted,dev-server \
  -e REPO_URL=https://github.com/SUNJOOSOFT/onggijonggi-chat \
  -e RUNNER_TOKEN \
  -e DISABLE_AUTOMATIC_DEREGISTRATION=true \
  -e CONFIGURED_ACTIONS_RUNNER_FILES_DIR=/runner-data \
  -v /home/ogjg/gh-runner-data:/runner-data \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -v /home/ogjg/agent-onggijonggi:/home/ogjg/agent-onggijonggi \
  6a8025acd8a6 ./run.sh
```

- `-e RUNNER_TOKEN`은 값을 적지 않고 그대로 둔다. 다시 등록할 때 넣는 환경변수를 넘기는 자리다.
- `6a8025acd8a6`은 서버에 받아 둔 `myoung34/github-runner` 이미지다. 지워졌으면 Ubuntu 20.04 기반인 `myoung34/github-runner:2.338.2-ubuntu-focal`을 쓴다(이 서버에서 돌려 보지는 않았다). `latest`는 더 새로운 Ubuntu 기반이라 이 서버에서 돌지 않을 수 있다.

## 4. 다시 등록하기

등록 정보 폴더가 없어졌거나, GitHub에서 러너가 지워졌을 때만 한다. 러너가 14일 넘게 접속하지 않으면 GitHub이 자동으로 지운다.

1. 저장소 **Admin** 권한이 있는 계정으로 Settings > Actions > Runners > New self-hosted runner에서 Linux·x64를 고르고, `./config.sh` 줄의 `--token` 뒤 값만 복사한다. 페이지의 다른 명령은 실행하지 않는다.
2. 기존 컨테이너를 지우고, 등록 정보 폴더는 이름을 바꿔 둔 뒤 새로 만든다. 대상이 없다는 오류가 나오면 다음 줄로 넘어간다.

   ```bash
   docker rm -f gh-runner-dev-server
   mv /home/ogjg/gh-runner-data /home/ogjg/gh-runner-data-old
   mkdir -m 700 /home/ogjg/gh-runner-data
   ```

3. 토큰을 넣는다. 첫 줄을 실행하고 토큰을 붙여넣은 뒤 Enter를 누르고, 그다음 둘째 줄을 실행한다. 토큰은 화면과 명령 기록에 남지 않는다.

   ```bash
   read -rs RUNNER_TOKEN
   export RUNNER_TOKEN
   ```

4. 같은 창에서 [3. 컨테이너 다시 만들기](#3-컨테이너-다시-만들기)의 `docker run`을 실행한다.
5. 토큰을 비우고 1번으로 확인한다.

   ```bash
   unset RUNNER_TOKEN
   ```

`Listening for Jobs`가 보이면 끝이다. 토큰은 채팅·이슈·PR에 붙이지 않는다. 정상으로 도는 것을 확인한 뒤 `gh-runner-data-old`를 지운다. 컨테이너가 폴더 주인을 바꿔 두므로 권한 오류가 나면 `sudo`로 지운다.

## 멈춘 것을 아는 방법

- CD가 실패하면 `cd.yml`이 메인테이너를 멘션한 이슈를 만든다.
- CD가 러너를 1시간, 승인을 6시간 넘게 기다리면 [`cd-watchdog.yml`](../.github/workflows/cd-watchdog.yml)이 `[CD 지연]` 이슈를 만든다.
- 배포할 것이 없는 동안 러너만 꺼지면 알림이 오지 않는다. 다음 CD가 기다리기 시작해야 알 수 있다.
