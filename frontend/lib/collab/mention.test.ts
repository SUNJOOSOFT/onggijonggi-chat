import { describe, expect, it } from 'vitest';
import { addMention, mentionedKinds, mentionsAi, withMention } from './mention';

describe('mentionsAi', () => {
  it('대소문자를 가리지 않고 잡는다', () => {
    expect(mentionsAi('@AI 이 조항 알려줘')).toBe(true);
    expect(mentionsAi('@ai 이 조항 알려줘')).toBe(true);
    expect(mentionsAi('문장 중간에 @Ai 넣어도 된다')).toBe(true);
  });

  it('멘션이 없는 참여자 간 대화는 거짓이다', () => {
    expect(mentionsAi('오늘 회의 몇 시죠')).toBe(false);
    expect(mentionsAi('')).toBe(false);
    expect(mentionsAi('메일 주소는 ai@example.com 입니다')).toBe(false);
  });

  it('단어가 이어지면 멘션이 아니지만, 한글이 붙는 건 멘션이다', () => {
    expect(mentionsAi('@AIssistant 에게 물어봐')).toBe(false);
    expect(mentionsAi('@AI야 이거 뭐야')).toBe(true);
  });

  it('앞뒤 식별자 문자가 붙으면 멘션이 아니다', () => {
    expect(mentionsAi('team@AI 알려줘')).toBe(false);
    expect(mentionsAi('@AIX 알려줘')).toBe(false);
    expect(mentionsAi('@AI_1 알려줘')).toBe(false);
  });
});

describe('mentionedKinds (#357)', () => {
  it('에이전트 멘션을 대소문자 없이 종류별로 모은다', () => {
    expect(mentionedKinds('@FIN 비용 검토')).toEqual(['fin']);
    expect(mentionedKinds('@law 이 조항은?')).toEqual(['law']);
    expect(mentionedKinds('@Sol 정리해줘')).toEqual(['sol']);
  });

  it('같은 종류를 여러 번 써도 한 종류로 센다', () => {
    expect(mentionedKinds('@AI 하나 @AI야 둘')).toEqual(['ai']);
  });

  it('여럿을 부르면 처음 쓴 순서대로 모은다(답하는 차례, 이슈 #548)', () => {
    expect(mentionedKinds('@FIN @LAW 같이 봐줘')).toEqual(['fin', 'law']);
    expect(mentionedKinds('@LAW @SOL 보고 @law 다시')).toEqual(['law', 'sol']);
  });

  it('서버와 같은 경계로 거른다', () => {
    expect(mentionedKinds('team@FIN 알려줘')).toEqual([]);
    expect(mentionedKinds('@FINAL 본')).toEqual([]);
    expect(mentionedKinds('@LAW_2')).toEqual([]);
    expect(mentionedKinds('@FIN야 비용은?')).toEqual(['fin']);
  });
});

describe('withMention (#357)', () => {
  it('멘션이 없으면 앞머리에 붙이고 곧바로 이어 칠 공백을 남긴다', () => {
    expect(withMention('', '@FIN')).toBe('@FIN ');
    expect(withMention('비용 검토', '@FIN')).toBe('@FIN 비용 검토');
  });

  it('이미 멘션이 있으면 쌓지 않고 바꾼다', () => {
    expect(withMention('@AI 비용 검토', '@FIN')).toBe('@FIN 비용 검토');
    expect(withMention('@FIN @LAW 같이', '@SOL')).toBe('@SOL 같이');
    expect(mentionedKinds(withMention('@LAW 이건?', '@FIN'))).toEqual(['fin']);
  });

  it('문장 중간의 멘션도 지워 한 종류만 남긴다', () => {
    expect(withMention('이거 @LAW 로 봐줘', '@FIN')).toBe('@FIN 이거  로 봐줘');
  });
});

describe('addMention (#548)', () => {
  it.each([
    ['', '@SOL '],
    ['비용 검토', '@SOL 비용 검토'],
    ['@FIN 비용 검토', '@FIN @SOL 비용 검토'],
    ['@FIN', '@FIN @SOL '],
    // 붙은 조사는 가르지 않는다.
    ['@FIN야 봐줘', '@FIN야 @SOL 봐줘'],
    ['회의 내용 정리 @FIN', '회의 내용 정리 @FIN @SOL '],
    ['@FIN 먼저 보고 @LAW 도\n봐줘', '@FIN 먼저 보고 @LAW @SOL 도\n봐줘'],
  ])('더한 전문가는 늘 마지막 차례다: %j', (content, expected) => {
    const added = addMention(content, '@SOL');

    expect(added).toBe(expected);
    expect(mentionedKinds(added)).toEqual([...mentionedKinds(content), 'sol']);
  });

  it('이미 부른 전문가면 글을 바꾸지 않는다', () => {
    expect(addMention('@FIN @sol 봐줘', '@SOL')).toBe('@FIN @sol 봐줘');
  });

  it('@AI가 들어 있으면 그 전문가 하나로 바꾼다', () => {
    expect(addMention('@AI 봐줘', '@SOL')).toBe('@SOL 봐줘');
    expect(addMention('@AI @SOL 봐줘', '@SOL')).toBe('@SOL 봐줘');
  });
});
