// @vitest-environment jsdom

import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';

import type { Citation } from '@/lib/api/chat';
import { CitationsPanel } from './citations-panel';

afterEach(cleanup);

describe('CitationsPanel', () => {
  it('hides the loading indicator after an empty citation result', () => {
    const { rerender } = render(
      <CitationsPanel state={{ status: 'loading' }} />,
    );
    expect(screen.getByText('근거 검색 중...')).toBeTruthy();

    rerender(
      <CitationsPanel
        state={{
          status: 'success',
          citations: [],
          restrictedResultsOmitted: false,
        }}
      />,
    );

    expect(screen.queryByText('근거 검색 중...')).toBeNull();
    expect(screen.queryByRole('button')).toBeNull();
  });

  it('shows a human-readable location next to the title when loc is present', () => {
    render(
      <CitationsPanel
        state={{
          status: 'success',
          citations: [
            {
              docId: 'doc-1',
              title: '규정.pdf',
              snippet: '연차는 사흘 전에 신청한다.',
              score: 0.9,
              loc: 'page=3',
            },
          ],
          restrictedResultsOmitted: false,
        }}
      />,
    );

    fireEvent.click(screen.getByRole('button'));

    expect(screen.getByText(/3쪽/)).toBeTruthy();
  });

  it('omits the location when loc is missing (past messages) or has an unknown shape', () => {
    render(
      <CitationsPanel
        state={{
          status: 'success',
          citations: [
            {
              docId: 'doc-1',
              title: '규정.pdf',
              snippet: '연차는 사흘 전에 신청한다.',
              score: 0.9,
            },
            {
              docId: 'doc-2',
              title: '취업규칙.docx',
              snippet: '제3조 근로시간',
              score: 0.8,
              loc: 'line=5',
            },
          ],
          restrictedResultsOmitted: false,
        }}
      />,
    );

    fireEvent.click(screen.getByRole('button'));

    expect(screen.queryByText(/쪽$/)).toBeNull();
    expect(screen.queryByText(/번째 문단$/)).toBeNull();
  });

  it('shows a notice when no evidence was found even with no citations', () => {
    render(
      <CitationsPanel
        state={{
          status: 'success',
          citations: [],
          restrictedResultsOmitted: false,
          groundingNotice: 'no_evidence',
        }}
      />,
    );

    expect(screen.getByText(/근거를 찾지 못했습니다/)).toBeTruthy();
    expect(screen.queryByText(/일반 지식/)).toBeNull();
  });

  it('shows a different notice when the document search itself failed', () => {
    render(
      <CitationsPanel
        state={{
          status: 'success',
          citations: [],
          restrictedResultsOmitted: false,
          groundingNotice: 'unavailable',
        }}
      />,
    );

    expect(screen.getByText(/검색을 하지 못했습니다/)).toBeTruthy();
    expect(screen.queryByText(/일반 지식/)).toBeNull();
  });

  describe('web sources (#401)', () => {
    const document: Citation = {
      kind: 'DOCUMENT',
      docId: 'doc-1',
      title: '규정.pdf',
      snippet: '연차는 사흘 전에 신청한다.',
      score: 0.9,
      chunkId: 'doc-1:1:0',
    };
    const searched: Citation = {
      kind: 'WEB',
      docId: null,
      title: 'Spring Guides',
      snippet: '가이드 모음',
      score: 0,
      url: 'https://www.spring.io/guides',
      query: '스프링 가이드',
      read: true,
    };
    const unsafe: Citation = {
      kind: 'WEB',
      docId: null,
      title: '수상한 링크',
      snippet: '',
      score: 0,
      url: 'javascript:alert(1)',
      query: '스프링 가이드',
      read: false,
    };

    it('shows only the web button when the answer used only the web', () => {
      render(
        <CitationsPanel state={{ status: 'success', citations: [searched] }} />,
      );

      expect(screen.getAllByRole('button')).toHaveLength(1);
      expect(screen.getByRole('button').textContent).toContain('웹 출처 (1건)');
      expect(screen.queryByText(/근거 검색됨/)).toBeNull();
    });

    it('keeps document citations and web sources under separate buttons', () => {
      render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [document, searched, unsafe],
            groundingNotice: null,
          }}
        />,
      );

      const buttons = screen.getAllByRole('button');
      expect(buttons.map((button) => button.textContent)).toEqual([
        expect.stringContaining('근거 검색됨 (1건)'),
        expect.stringContaining('웹 출처 (2건)'),
      ]);

      fireEvent.click(buttons[1]);

      expect(screen.getByText('검색어: “스프링 가이드”')).toBeTruthy();
      const link = screen.getByRole('link', {
        name: /^Spring Guides\s*\(새 탭에서 열림\)$/,
      });
      expect(link.getAttribute('href')).toBe('https://www.spring.io/guides');
      expect(link.getAttribute('target')).toBe('_blank');
      expect(link.getAttribute('rel')).toBe('noopener noreferrer');
      expect(link.getAttribute('title')).toBe('https://www.spring.io/guides');
      // 도메인은 제목과 다른 줄에 둔다(이슈 #443).
      const host = screen.getByText('spring.io');
      expect(host.hasAttribute('data-source-host')).toBe(true);
      expect(link.parentElement?.contains(host)).toBe(false);
      expect(screen.getAllByText('읽음')).toHaveLength(1);
      expect(screen.getByText('수상한 링크').closest('a')).toBeNull();
      expect(screen.queryByText('규정.pdf')).toBeNull();
    });

    it('shows the web button next to the no-evidence notice', () => {
      render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [searched],
            groundingNotice: 'no_evidence',
          }}
        />,
      );

      expect(screen.getByText(/근거를 찾지 못했습니다/)).toBeTruthy();
      expect(screen.getByRole('button').textContent).toContain('웹 출처');
    });

    it('ignores citation kinds it does not know', () => {
      const { container } = render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [{ ...document, kind: 'GENERATED' }],
          }}
        />,
      );

      expect(container.textContent).toBe('');
    });

    it('strips direction overrides from page text and falls back to the host', () => {
      // 방향 바꾸기 문자는 소스에 그대로 두면 보이지 않으니 코드 값으로 만든다.
      const RLO = String.fromCharCode(0x202e);
      const LRI = String.fromCharCode(0x2066);
      render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [
              {
                ...searched,
                title: `gpj.${RLO}exe`,
                snippet: `요약${RLO}끝`,
                query: `검색${LRI}어`,
              },
              {
                ...searched,
                title: '',
                url: 'https://b.com/x',
                query: null,
                read: false,
              },
            ],
          }}
        />,
      );

      fireEvent.click(screen.getByRole('button'));

      expect(screen.getByText('gpj.exe')).toBeTruthy();
      expect(screen.getByText('요약끝')).toBeTruthy();
      expect(screen.getByText('검색어: “검색어”')).toBeTruthy();
      const hostLink = screen.getByRole('link', {
        name: /^b\.com\s*\(새 탭에서 열림\)$/,
      });
      // 제목 자리에 도메인을 썼으면 도메인 줄을 또 두지 않는다.
      expect(
        hostLink.closest('li')?.querySelector('[data-source-host]'),
      ).toBeNull();
    });

    it('keeps the domain when the title only looks like it', () => {
      render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [
              { ...searched, title: 'WWW.b.com', url: 'https://b.com/' },
              { ...searched, title: 'wwwxb.com', url: 'https://b.com/x' },
            ],
          }}
        />,
      );

      fireEvent.click(screen.getByRole('button'));

      // "www." 뒤가 같으면 같은 도메인이고, "www" 뒤에 점이 없으면 다른 이름이다.
      expect(
        window.document.querySelectorAll('[data-source-host]'),
      ).toHaveLength(1);
    });

    it('points aria-controls at the list only while it is open', () => {
      render(
        <CitationsPanel state={{ status: 'success', citations: [searched] }} />,
      );
      const toggle = screen.getByRole('button');

      expect(toggle.getAttribute('aria-controls')).toBeNull();
      fireEvent.click(toggle);
      const listId = toggle.getAttribute('aria-controls');
      expect(listId && window.document.getElementById(listId)).toBeTruthy();
      expect(screen.getByText('읽음').getAttribute('title')).toBe(
        'AI가 이 페이지 본문을 읽었습니다',
      );
    });
  });

  describe('방 문서 근거 읽기 쉽게 하기(이슈 #443)', () => {
    it('align="end"면 패널과 버튼 줄이 오른쪽에 붙는다 — 목록을 펼쳐 칸이 넓어져도 버튼이 말풍선 아래에서 왼쪽으로 움직이지 않는다', () => {
      render(
        <CitationsPanel
          align="end"
          state={{ status: 'success', citations: [doc(), web()] }}
        />,
      );
      const toggles = screen.getAllByRole('button');
      expect(toggles[0].closest('.relative')?.className).toContain('self-end');
      expect(toggles[0].parentElement?.className).toContain('justify-end');
    });
    it('기본은 왼쪽 정렬이다 — 협업방의 AI 답변 아래는 그대로 둔다', () => {
      render(
        <CitationsPanel
          state={{ status: 'success', citations: [doc(), web()] }}
        />,
      );
      const toggles = screen.getAllByRole('button');
      expect(toggles[0].closest('.relative')?.className).not.toContain(
        'self-end',
      );
      expect(toggles[0].parentElement?.className).not.toContain('justify-end');
    });
    it('패널은 relative라, 링크 뒤의 숨김 글자(sr-only)가 페이지 스크롤 높이를 늘리지 않는다', () => {
      render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [
              {
                kind: 'WEB',
                docId: null,
                title: 'Spring Guides',
                snippet: '',
                score: 0,
                url: 'https://spring.io/guides',
              },
            ],
          }}
        />,
      );
      fireEvent.click(screen.getByRole('button'));
      const hidden = screen.getByText(/새 탭에서 열림/);
      expect(hidden.className).toContain('sr-only');
      expect(hidden.closest('.relative')).toBeTruthy();
    });
    const doc = (overrides: Partial<Citation> = {}): Citation => ({
      docId: 'doc-1',
      title: '취업규칙.docx',
      snippet: '연차는 사흘 전에 신청한다.',
      score: 0.66,
      loc: 'para=7',
      ...overrides,
    });
    const web = (overrides: Partial<Citation> = {}): Citation => ({
      kind: 'WEB',
      docId: null,
      title: 'Spring Guides',
      snippet: '요약',
      score: 0,
      url: 'https://spring.io/guides',
      query: null,
      read: false,
      ...overrides,
    });

    it('위치와 관련도에 이름표를 붙인다', () => {
      render(
        <CitationsPanel state={{ status: 'success', citations: [doc()] }} />,
      );
      fireEvent.click(screen.getByRole('button'));

      expect(screen.getByText('7번째 문단 · 관련도 66%')).toBeTruthy();
    });

    // 낱말로만 찾은 조각의 점수는 0~1이 아니다. 예전 답변에는 그 점수가 남아 있다.
    it('관련도로 읽을 수 없는 점수는 보이지 않는다', () => {
      render(
        <CitationsPanel
          state={{ status: 'success', citations: [doc({ score: 7.3 })] }}
        />,
      );
      fireEvent.click(screen.getByRole('button'));

      expect(screen.getByText('7번째 문단')).toBeTruthy();
      expect(screen.queryByText(/관련도/)).toBeNull();
    });

    it('위치가 없으면 관련도만 보인다', () => {
      render(
        <CitationsPanel
          state={{ status: 'success', citations: [doc({ loc: null })] }}
        />,
      );
      fireEvent.click(screen.getByRole('button'));

      expect(screen.getByText('관련도 66%')).toBeTruthy();
    });

    it('발췌의 마크다운 기호를 걷어 낸다', () => {
      render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [
              doc({ snippet: '## 제3조 (연차)\n**사흘 전**에 신청한다.' }),
            ],
          }}
        />,
      );
      fireEvent.click(screen.getByRole('button'));

      expect(screen.queryByText(/##/)).toBeNull();
      expect(screen.getByText(/제3조 \(연차\)/).textContent).toBe(
        '제3조 (연차)\n사흘 전에 신청한다.',
      );
    });

    it('긴 발췌는 접어 두고 "더 보기"로 펼친다', () => {
      render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [doc({ snippet: '긴 본문 '.repeat(60) })],
          }}
        />,
      );
      fireEvent.click(screen.getByRole('button'));

      const more = screen.getByRole('button', { name: '더 보기' });
      expect(more.getAttribute('aria-expanded')).toBe('false');
      expect(document.querySelector('.line-clamp-3')).toBeTruthy();

      fireEvent.click(more);

      expect(
        screen
          .getByRole('button', { name: '접기' })
          .getAttribute('aria-expanded'),
      ).toBe('true');
      expect(document.querySelector('.line-clamp-3')).toBeNull();
    });

    it('짧은 발췌에는 "더 보기"가 없다', () => {
      render(
        <CitationsPanel state={{ status: 'success', citations: [doc()] }} />,
      );
      fireEvent.click(screen.getByRole('button'));

      expect(screen.queryByRole('button', { name: '더 보기' })).toBeNull();
    });

    it('두 목록을 함께 펼치면 구역 이름으로 나뉜다', () => {
      render(
        <CitationsPanel
          state={{ status: 'success', citations: [doc(), web()] }}
        />,
      );
      for (const button of screen.getAllByRole('button')) {
        fireEvent.click(button);
      }

      expect(screen.getByText('방 문서 근거')).toBeTruthy();
      expect(screen.getByText('웹 출처')).toBeTruthy();
    });

    it('읽음 배지는 눈 아이콘과 함께 보이고 읽지 않은 출처에는 없다', () => {
      render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [
              web({ read: true }),
              web({ title: '다른 글', url: 'https://b.com/x' }),
            ],
          }}
        />,
      );
      fireEvent.click(screen.getByRole('button'));

      const badge = screen.getByText('읽음');
      expect(badge.querySelector('svg')).toBeTruthy();
      expect(screen.getAllByText('읽음')).toHaveLength(1);
    });

    it('웹 출처 도메인은 제목 아래 줄에 따로 보인다', () => {
      render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [web({ title: '아주 긴 제목 '.repeat(8) })],
          }}
        />,
      );
      fireEvent.click(screen.getByRole('button'));

      const host = screen.getByText('spring.io');
      expect(host.tagName).toBe('DIV');
      expect(host.hasAttribute('data-source-host')).toBe(true);
    });

    it('목록은 길어지면 안에서 스크롤한다', () => {
      const many = Array.from({ length: 20 }, (_, i) =>
        web({ title: `출처 ${i}`, url: `https://s${i}.com/` }),
      );
      render(<CitationsPanel state={{ status: 'success', citations: many }} />);
      fireEvent.click(screen.getByRole('button'));

      expect(document.querySelector('ul.overflow-y-auto')).toBeTruthy();
      expect(document.querySelectorAll('li')).toHaveLength(20);
    });

    it('아이콘은 스크린리더가 읽지 않고, 접힌 상태의 화살표는 돌아가지 않는다', () => {
      render(
        <CitationsPanel state={{ status: 'success', citations: [doc()] }} />,
      );
      const toggle = screen.getByRole('button');

      expect(toggle.textContent).toBe('근거 검색됨 (1건)');
      expect(toggle.querySelector('.rotate-180')).toBeNull();
      fireEvent.click(toggle);
      expect(toggle.querySelector('.rotate-180')).toBeTruthy();
    });
  });

  describe('방 대화 출처(이슈 #531)', () => {
    const said: Citation = {
      kind: 'CONVERSATION',
      docId: null,
      title: '12/24 14:03 황정민\u202e 대리',
      snippet: 'A사로 합시다\n단, 유지보수 조건부터',
      score: 0,
      msgId: 'm-8',
    };

    it('버튼을 따로 두고, 항목을 누르면 그 메시지로 간다', () => {
      const onJumpToMessage = vi.fn();
      render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [said],
            groundingNotice: 'no_evidence',
          }}
          onJumpToMessage={onJumpToMessage}
        />,
      );

      // 대화 출처가 있어도 문서 근거가 없다는 안내는 그대로 보인다.
      expect(screen.getByText('문서에서 근거를 찾지 못했습니다.')).toBeTruthy();
      const toggle = screen.getByRole('button', { name: '방 대화 (1건)' });
      fireEvent.click(toggle);
      const item = screen.getByRole('button', {
        name: /12\/24 14:03 황정민 대리/,
      });
      expect(item.textContent).toContain('A사로 합시다\n단, 유지보수');
      expect(item.textContent).not.toContain('\u202e');
      fireEvent.click(item);
      expect(onJumpToMessage).toHaveBeenCalledExactlyOnceWith('m-8');
      expect(screen.queryByText('메시지를 찾는 중…')).toBeNull();
    });

    it('찾는 중인 항목에만 표시한다', () => {
      render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [said, { ...said, msgId: 'm-9' }],
          }}
          onJumpToMessage={() => undefined}
          seekingMessageId="m-9"
        />,
      );
      fireEvent.click(screen.getByRole('button', { name: '방 대화 (2건)' }));

      expect(screen.getAllByText('메시지를 찾는 중…')).toHaveLength(1);
    });

    it('이동할 수 없으면 누를 수 없는 글로만 보인다', () => {
      render(
        <CitationsPanel
          state={{ status: 'success', citations: [{ ...said, msgId: null }] }}
          onJumpToMessage={() => undefined}
        />,
      );
      fireEvent.click(screen.getByRole('button', { name: '방 대화 (1건)' }));

      expect(screen.getAllByRole('button')).toHaveLength(1);
      expect(screen.getByText(/A사로 합시다/)).toBeTruthy();
    });
  });

  describe('서류철 근거(이슈 #537)', () => {
    const rule: Citation = {
      kind: 'KNOWLEDGE',
      docId: 'k-1',
      title: '예산 편성 규정',
      snippet: '예산은 11월까지 편성한다.',
      score: 0.82,
      chunkId: 'k-1:4:0',
      loc: 'page=4',
      node: '재무팀',
      version: 3,
    };

    it('서류철 근거만 있어도 버튼을 따로 두고, 누르면 노드·이름·버전·쪽과 발췌를 보인다', () => {
      render(
        <CitationsPanel state={{ status: 'success', citations: [rule] }} />,
      );

      expect(screen.queryByRole('button', { name: /근거 검색됨/ })).toBeNull();
      expect(screen.queryByText('예산은 11월까지 편성한다.')).toBeNull();
      fireEvent.click(screen.getByRole('button', { name: '서류철 (1건)' }));

      expect(screen.getByText('재무팀 · 예산 편성 규정 (v3)')).toBeTruthy();
      expect(screen.getByText(/4쪽 · 관련도 82%/)).toBeTruthy();
      expect(screen.getByText('예산은 11월까지 편성한다.')).toBeTruthy();
      expect(screen.queryByRole('link')).toBeNull();
    });

    it('유사도가 없는 근거에는 관련도를 보이지 않는다', () => {
      render(
        <CitationsPanel
          state={{ status: 'success', citations: [{ ...rule, score: 0 }] }}
        />,
      );
      fireEvent.click(screen.getByRole('button', { name: '서류철 (1건)' }));

      expect(screen.getByText('4쪽')).toBeTruthy();
      expect(screen.queryByText(/관련도/)).toBeNull();
    });

    it('방 문서 근거와 건수·목록을 섞지 않는다', () => {
      render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [
              {
                docId: 'd-1',
                title: '회의록.pdf',
                snippet: '회의',
                score: 0.5,
              },
              rule,
            ],
          }}
        />,
      );

      fireEvent.click(
        screen.getByRole('button', { name: '근거 검색됨 (1건)' }),
      );
      expect(screen.getByText('회의록.pdf')).toBeTruthy();
      expect(screen.queryByText(/예산 편성 규정/)).toBeNull();
    });

    it('노드나 버전이 없으면 이름만 보인다', () => {
      render(
        <CitationsPanel
          state={{
            status: 'success',
            citations: [{ ...rule, node: null, version: null }],
          }}
        />,
      );
      fireEvent.click(screen.getByRole('button', { name: '서류철 (1건)' }));

      expect(screen.getByText('예산 편성 규정')).toBeTruthy();
    });
  });

  it('renders nothing when there is no citation, no restriction, and no notice', () => {
    const { container } = render(
      <CitationsPanel
        state={{
          status: 'success',
          citations: [],
          restrictedResultsOmitted: false,
          groundingNotice: null,
        }}
      />,
    );

    expect(container.textContent).toBe('');
  });
});
