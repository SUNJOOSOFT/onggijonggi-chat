/********************************************************
 파일명 : activity.test.ts (lib/chat)
 설 명 : 도구 실행 중 표시 문구가 종류 코드로 골라지고 대상이 붙는지, 모르는 코드면 일반 문구인지(이슈 #397).
 *********************************************************/

import { describe, expect, it } from 'vitest';
import { activityLabel, collabActivityLabel } from './activity';

describe('collabActivityLabel', () => {
  it('첫 글자를 기다리는 중만 1:1과 다르게 부르고, 도구 문구는 같다(이슈 #551)', () => {
    expect(collabActivityLabel('THINKING', null)).toBe('답변 준비 중…');
    expect(activityLabel('THINKING', null)).toBe('생각 중…');
    expect(collabActivityLabel('WEB_SEARCH', '서울 날씨')).toBe(
      activityLabel('WEB_SEARCH', '서울 날씨'),
    );
  });
});

describe('activityLabel', () => {
  it('종류별 문구에 대상을 붙인다', () => {
    expect(activityLabel('WEB_SEARCH', '서울 날씨')).toBe(
      '웹 검색 중… 서울 날씨',
    );
    expect(activityLabel('KNOWLEDGE_SEARCH', '연차')).toBe(
      '서류철 찾는 중… 연차',
    );
    expect(activityLabel('WEB_FETCH', 'https://example.org')).toBe(
      '페이지 읽는 중… https://example.org',
    );
    expect(activityLabel('DOCUMENT_SEARCH', '연장근로')).toBe(
      '방 문서 찾는 중… 연장근로',
    );
    expect(activityLabel('DOCUMENT_REVISE', '규정.docx')).toBe(
      '개정본 만드는 중… 규정.docx',
    );
    expect(activityLabel('DOCUMENT_CREATE', '주간 보고')).toBe(
      '문서 만드는 중… 주간 보고',
    );
    expect(activityLabel('MEMORY_SAVE', null)).toBe('기억 저장하는 중…');
    expect(activityLabel('SKILL_DRAFT', null)).toBe('스킬 초안 만드는 중…');
  });

  it('주소의 %인코딩은 풀어서 보이고, 풀 수 없으면 그대로 둔다', () => {
    expect(
      activityLabel(
        'WEB_FETCH',
        'https://ko.wikipedia.org/wiki/%EA%B5%AD%ED%9A%8C',
      ),
    ).toBe('페이지 읽는 중… https://ko.wikipedia.org/wiki/국회');
    expect(activityLabel('WEB_FETCH', 'https://x.org/%E0%A4%A')).toBe(
      '페이지 읽는 중… https://x.org/%E0%A4%A',
    );
  });

  it('풀면 제어·방향 바꾸기 문자가 드러나는 주소는 풀지 않는다', () => {
    expect(activityLabel('WEB_FETCH', 'https://x.org/a%0Ab')).toBe(
      '페이지 읽는 중… https://x.org/a%0Ab',
    );
    expect(activityLabel('WEB_FETCH', 'https://x.org/%E2%80%AEfdp.exe')).toBe(
      '페이지 읽는 중… https://x.org/%E2%80%AEfdp.exe',
    );
  });

  it('검색어·파일 이름의 방향 바꾸기 문자는 빼고 보인다', () => {
    expect(
      activityLabel(
        'DOCUMENT_REVISE',
        `규정${String.fromCodePoint(0x202e)}xcod.exe`,
      ),
    ).toBe('개정본 만드는 중… 규정xcod.exe');
  });

  it('불러오는 스킬의 이름을 보인다(이슈 #539)', () => {
    expect(activityLabel('SKILL_LOAD', '회의록 작성')).toBe(
      '업무 절차 불러오는 중… 회의록 작성',
    );
    expect(activityLabel('SKILL_LOAD', null)).toBe('업무 절차 불러오는 중…');
  });

  it('대상이 없으면 문구만, 모르는 코드면 일반 문구', () => {
    expect(activityLabel('WEB_SEARCH', null)).toBe('웹 검색 중…');
    expect(activityLabel('DOCUMENT_CREATE', null)).toBe('문서 만드는 중…');
    expect(activityLabel('CONVERSATION_READ', null)).toBe('지난 대화 읽는 중…');
    expect(activityLabel('DOCUMENT_GENERATE', '보고서')).toBe(
      '작업 중… 보고서',
    );
    expect(activityLabel('TOOL', null)).toBe('작업 중…');
  });
});
