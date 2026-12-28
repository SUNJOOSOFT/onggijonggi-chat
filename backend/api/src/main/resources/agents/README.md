# 전문가 기본판 문서

협업방에서 멘션하는 전문가(`@SOL`·`@FIN`·`@LAW`)의 제품 기본판이다. 문서 하나가 전문가 한 명이고, 서버가 뜰 때
`AgentDefinitions`가 한 번 읽는다. 고치면 서버를 다시 띄워야 반영된다.

문서가 빠졌거나 아래 형식에 맞지 않으면 서버가 뜨지 않는다. 이 파일(`README.md`)은 읽지 않는다.

## 형식

`---`로 감싼 머리말(YAML) 뒤에 본문을 쓴다. 파일 이름은 `<key>.md`다.

```markdown
---
key: fin
label: FIN
color: emerald
description: 재무 분석
handoff: [law, sol]
---

당신은 조직의 의사결정을 지원하는 재무 분석 AI, @FIN입니다.
```

| 머리말 | 뜻 |
|---|---|
| `key` | 멘션 키. `sol`·`fin`·`law` 중 하나 |
| `label` | 화면에 보이는 이름 |
| `color` | 배지 색(Tailwind 색 이름) |
| `description` | 한 줄 역할. 회사가 관리 화면(`/admin/knowledge`)에서 바꾸면 화면에는 그 글이 보인다 |
| `handoff` | 이 전문가의 답변을 넘겨줄 전문가의 `key` 목록. 답변 아래 [LAW에게도 물어보기] 버튼이 이 순서로 보인다 |
| `categories` | 대화 요약에서 먼저 볼 안건의 분야 목록(이슈 #532). 문서 태깅의 분야 이름과 같게 적는다 |

`handoff`와 `categories`만 생략할 수 있다. `handoff`를 생략하면 버튼이 없고, `categories`를 생략하면 요약을 번호 순서로 본다. 자기 자신이나 같은 전문가를 두 번 적으면 서버가 뜨지 않는다. `label`·`color`·
`description`·`handoff`는 화면이 쓰는 값(`frontend/lib/collab/agents.ts`, `frontend/components/collab/agent-style.ts`)과 같아야
하며, 다르면 프론트 테스트가 실패한다.

`skills`·`knowledge`는 나중에 쓰려고 예약한 이름이다. 그 기능이 들어오기 전에 쓰면 다른 모르는 이름과
마찬가지로 서버가 뜨지 않는다.

## 본문

- 앞뒤 빈 줄을 뺀 글자 그대로 맨 앞 시스템 메시지의 한 구획이 된다. 순서는 이름표 형식 안내(`SpeakerLabels.GUIDE`) → 회의록
  지시문(`ThreadConversationTool.MINUTES_GUIDE`) → 회사 공통 지침 → **이 본문** → 회사가 이 전문가에 덧붙인 지침이다
  (`FrontSystemPrompt`). 회의록 형식은 본문에 다시 적지 않는다. 한 메시지에서 전문가를 여럿
  부르면 회의록 지시문은 첫 전문가에게만 들어간다(이슈 #548).
- 근거를 무엇으로 삼는지만 적고 **웹 사용 규칙은 넣지 않는다.** 웹을 언제 쓰는지는 방 문서 검색 결과별
  지시(`ThreadMessageDispatcher`, 이슈 #368)가 정하고, 여기서 "문서만"이라고 하면 그 지시와 부딪힌다.
- 버전은 본문의 SHA-256으로 자동 계산한다. 머리말만 고치면 바뀌지 않는다.
