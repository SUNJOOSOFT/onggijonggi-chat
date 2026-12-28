/********************************************************
 파일명 : citations.test.ts (lib/chat)
 설 명 : 근거 종류 기본값, 같은 근거를 가리는 키, 링크로 열 웹 주소 판정(이슈 #401).
 *********************************************************/

import type { Citation } from '@/lib/api/chat';
import { describe, expect, it } from 'vitest';
import {
  citationGrade,
  citationKey,
  citationKind,
  hostOf,
  plainSnippet,
  safeWebUrl,
  topGrade,
} from './citations';

const base: Citation = { title: '제목', snippet: '발췌', score: 0.5 };

describe('citationKind', () => {
  it('kind가 없던 과거 근거는 방 문서다', () => {
    expect(citationKind({ ...base, docId: 'd1' })).toBe('DOCUMENT');
    expect(citationKind({ ...base, kind: 'WEB' })).toBe('WEB');
  });
});

describe('citationKey', () => {
  it('방 문서는 청크, 없으면 문서로 가린다', () => {
    expect(citationKey({ ...base, docId: 'd1', chunkId: 'd1:2:0' })).toBe(
      'd1:2:0',
    );
    expect(citationKey({ ...base, docId: 'd1' })).toBe('d1');
  });

  it('웹 출처는 주소로 가리고, 없으면 null이다', () => {
    expect(
      citationKey({ ...base, kind: 'WEB', docId: null, url: 'https://a.com/' }),
    ).toBe('https://a.com/');
    expect(citationKey({ ...base, kind: 'WEB', docId: null })).toBeNull();
  });

  it('방 대화 출처는 메시지로 가리고, 없으면 null이다(이슈 #531)', () => {
    expect(citationKey({ ...base, kind: 'CONVERSATION', msgId: 'm1' })).toBe(
      'm1',
    );
    expect(citationKey({ ...base, kind: 'CONVERSATION' })).toBeNull();
  });
});

describe('서류철 근거(이슈 #537)', () => {
  const knowledge: Citation = {
    ...base,
    kind: 'KNOWLEDGE',
    docId: 'k1',
    chunkId: 'k1:4:0',
    grade: 'SECRET',
  };

  it('청크로 가린다', () => {
    expect(citationKey(knowledge)).toBe('k1:4:0');
    expect(citationKey({ ...knowledge, chunkId: null })).toBe('k1');
  });

  it('답할 때의 등급을 쓰고, 등급이 없던 과거 근거는 방 문서 목록에서 찾지 않는다', () => {
    const documents = [{ id: 'k1', grade: 'SECRET' as const }];
    expect(citationGrade(knowledge, [])).toBe('SECRET');
    expect(topGrade([knowledge], [])).toBe('SECRET');
    expect(citationGrade({ ...knowledge, grade: null }, documents)).toBeNull();
  });
});

describe('safeWebUrl', () => {
  it('http·https만 링크로 연다', () => {
    expect(safeWebUrl('https://spring.io/guides')).toBe(
      'https://spring.io/guides',
    );
    expect(safeWebUrl('http://a.com')).toBe('http://a.com/');
    expect(safeWebUrl('javascript:alert(1)')).toBeNull();
    expect(safeWebUrl('data:text/html,hi')).toBeNull();
    expect(safeWebUrl('//evil.com/x')).toBeNull();
    expect(safeWebUrl('HTTPS://A.com/x')).toBe('https://a.com/x');
    expect(safeWebUrl('주소 아님')).toBeNull();
    expect(safeWebUrl(null)).toBeNull();
  });
});

describe('hostOf', () => {
  it('www.를 뗀 호스트를 돌려준다', () => {
    expect(hostOf('https://www.spring.io/guides')).toBe('spring.io');
    expect(hostOf('잘못된 주소')).toBeNull();
  });
});

describe('plainSnippet', () => {
  it('제목 표시·굵게·코드·링크·인용 기호를 걷어 낸다', () => {
    expect(
      plainSnippet(
        '## 제3조 (연차)\n**사흘 전**에 `신청`한다. [규정](http://x)\n> 참고',
      ),
    ).toBe('제3조 (연차)\n사흘 전에 신청한다. 규정\n참고');
  });

  it('목록 표시는 • 로 바꾸고, 본문의 별표·밑줄은 건드리지 않는다', () => {
    expect(plainSnippet('- 하나\n* 둘\n5*3=15 와 a_b')).toBe(
      '• 하나\n• 둘\n5*3=15 와 a_b',
    );
  });

  it('이어진 빈 줄은 한 줄로 줄이고 앞뒤 공백을 뗀다', () => {
    expect(plainSnippet('\n\n앞\n\n\n\n뒤\n\n')).toBe('앞\n\n뒤');
  });
});

describe('방 문서 근거의 등급(이슈 #544)', () => {
  const doc = (docId: string, grade?: string | null): Citation => ({
    docId,
    title: '규정',
    snippet: '',
    score: 1,
    grade,
  });
  const documents = [
    { id: 'judged', grade: 'SECRET' as const },
    { id: 'waiting', grade: 'PENDING' as const },
  ];

  it('답할 때의 등급이 있으면 그 뒤에 바뀐 등급을 따르지 않는다', () => {
    expect(citationGrade(doc('judged', 'NORMAL'), documents)).toBe('NORMAL');
  });

  it('판정 전이었거나 등급이 없으면 문서 목록에서 지금 등급을 찾는다', () => {
    expect(citationGrade(doc('judged', 'PENDING'), documents)).toBe('SECRET');
    expect(citationGrade(doc('judged'), documents)).toBe('SECRET');
    expect(citationGrade(doc('waiting', 'PENDING'), documents)).toBe('PENDING');
    expect(citationGrade(doc('deleted', 'PENDING'), documents)).toBe('PENDING');
    expect(citationGrade(doc('deleted', null), documents)).toBeNull();
  });

  it('웹·방 대화 근거에는 등급이 없다', () => {
    expect(
      citationGrade({ ...doc('judged', 'SECRET'), kind: 'WEB' }, documents),
    ).toBeNull();
  });

  it('대외비 이상만 답변의 등급이 되고 가장 높은 것을 고른다', () => {
    const top = (...grades: string[]) =>
      topGrade(
        grades.map((grade) => doc('x', grade)),
        [],
      );
    expect(top('INTERNAL', 'SECRET', 'NORMAL')).toBe('SECRET');
    expect(top('NORMAL', 'INTERNAL')).toBe('INTERNAL');
    expect(top('NORMAL', 'PENDING')).toBeNull();
    expect(top()).toBeNull();
  });
});
