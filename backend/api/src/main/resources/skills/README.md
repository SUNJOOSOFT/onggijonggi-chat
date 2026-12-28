# 제품 내장 스킬

회의록처럼 정해진 절차가 있는 요청에 AI가 따르는 업무 절차다(이슈 #539). 폴더 하나가 스킬 하나이고, 서버가 뜰 때 `SkillDefinitions`가
한 번 읽는다. 고치면 서버를 다시 띄워야 반영된다.

모델은 처음에 이름과 설명만 보고, 요청과 맞으면 `loadSkill` 도구(`LoadSkillTool`)로 본문을 불러온다. 협업방에만 붙는다.

스킬이 하나도 없는 것은 괜찮지만, 있는 스킬이 아래 형식에 맞지 않으면 서버가 뜨지 않는다. 이 파일(`README.md`)은 읽지 않는다.

## 형식

[Agent Skills](https://agentskills.io/specification) 표준을 따른다. 문서는 `<name>/SKILL.md`이고, `---`로 감싼 머리말(YAML) 뒤에 본문을 쓴다.

```markdown
---
name: meeting-minutes
description: 회의록을 쓰거나 이 방에서 나눈 대화를 정리할 때 따르는 절차. "회의록 써줘"처럼 부탁받으면 쓴다.
metadata:
  label: 회의록 작성
  experts: common
---

- 답변 본문에 바로 쓴다.
```

| 머리말 | 뜻 |
|---|---|
| `name` | 폴더 이름과 같다. 영문 소문자·숫자·하이픈, 64자까지. 하이픈은 글자 사이에 하나씩만 쓴다. 회사가 이미 만든 조직 스킬(이슈 #540)과 겹치면 이 스킬이 쓰이고 조직 스킬은 빠진다 |
| `description` | 언제 쓰는 스킬인지. 모델이 이것만 보고 고르므로 사람들이 실제로 쓰는 말을 넣는다. 1024자까지 |
| `metadata.label` | 화면에 보이는 이름("업무 절차 불러오는 중… 회의록 작성") |
| `metadata.experts` | 쓸 수 있는 전문가. `common`·`sol`·`fin`·`law`를 쉼표로 나눠 한 번씩 적는다. `@AI`는 `common`만, 전문가는 자기 것과 `common`을 쓴다 |

모두 꼭 적는다. 표준의 `license`·`compatibility`·`allowed-tools`는 적어도 되지만 쓰지 않는다. 그 밖의 이름은 서버가 뜨지 않게 막고,
`metadata` 안의 다른 이름은 막지 않는다.

## 본문

- 글만 쓴다. `scripts/`·`references/`·`assets/` 폴더가 있으면 서버가 뜨지 않는다.
- 길이 상한은 `app.thread.ai.skill.max-body-chars`(기본 6000자)다.
- 근거·출처·웹·발언자 형식 규칙은 적지 않는다. 부딪히면 제품 규칙을 따르라는 말이 본문 앞에 늘 붙는다.
- 대화를 어디까지 읽는지는 대화 읽기 도구(`readConversation`)의 안내가 맡으므로 적지 않는다.
- 버전은 본문의 SHA-256으로 자동 계산하고, 불러온 스킬의 이름과 버전이 답변의 `pyl_json`에 남는다.
- 한 메시지에서 전문가를 여럿 부르면 `meeting-minutes`는 첫 전문가에게만 보인다(이슈 #548).
