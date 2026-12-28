/********************************************************
 파일명 : documents.test.ts (lib/knowledge)
 설 명 : 서류철의 상태·실패 이유·등급(이슈 #545)·전문가 추천·파일 확인 규칙(이슈 #538). 카테고리와 실패 코드는 백엔드에도 적혀 있어, 한쪽만
 고치면 여기서 깨지게 백엔드 파일을 읽어 견준다.
 *********************************************************/

import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';

import type {
  KnowledgeDocument,
  KnowledgeGrading,
  KnowledgeVersion,
} from '@/lib/api/knowledge';
import {
  CATEGORY_MARKS,
  blockedReason,
  changedAt,
  describeJudgment,
  describeStatus,
  failureReason,
  fileProblem,
  isLowering,
  isProcessing,
  isUnchanged,
  recommendedMark,
  titleOf,
  titleProblem,
} from './documents';

const BACKEND = path.resolve(import.meta.dirname, '../../../backend');
const source = (file: string) =>
  readFileSync(path.join(BACKEND, file), 'utf-8');

const version = (
  seq: number,
  status: KnowledgeVersion['status'],
  error: string | null = null,
): KnowledgeVersion => ({
  id: `v${seq}`,
  seq,
  fileName: '규정.pdf',
  fileSize: 1,
  status,
  error,
  userName: null,
  createdAt: '2026-12-28T00:00:00Z',
});
const names = { NORMAL: '공개', INTERNAL: '사내용', SECRET: '극비' };
const grading = (
  overrides: Partial<KnowledgeGrading> = {},
): KnowledgeGrading => ({
  grade: 'NORMAL',
  picked: 'NORMAL',
  judged: 'NORMAL',
  reason: null,
  error: null,
  nextAt: null,
  blocked: null,
  ...overrides,
});
const document = (
  current: KnowledgeVersion | null,
  latest: KnowledgeVersion,
  overrides: Partial<KnowledgeDocument> = {},
): KnowledgeDocument => ({
  id: 'd',
  nodeId: 'n',
  title: '예산 규정',
  agents: ['common'],
  category: null,
  grading: grading(),
  current,
  latest,
  createdAt: '2026-12-01T00:00:00Z',
  updatedAt: '2026-12-01T00:00:00Z',
  ...overrides,
});

describe('describeStatus', () => {
  const ready = version(2, 'READY');
  const reprocessing = version(2, 'PROCESSING');
  const stale = version(2, 'READY', 'RETRY_EXHAUSTED:INDEX_UNAVAILABLE');
  it.each([
    [null, version(1, 'PROCESSING'), '처리 중', true, []],
    [null, version(1, 'FAILED', 'EMPTY_TEXT'), '처리 실패', false, [null]],
    [ready, ready, '사용 중(v2)', false, []],
    [
      ready,
      version(3, 'PROCESSING'),
      '사용 중(v2) · 새 버전 처리 중(v3)',
      true,
      [],
    ],
    [
      ready,
      version(3, 'FAILED', 'UNREADABLE'),
      '사용 중(v2) · 새 버전 처리 실패(v3)',
      false,
      ['이전 버전(v2)을 계속 씁니다.'],
    ],
    // 버전 교체를 되돌리는 동안과, 그 처리가 실패한 뒤.
    [
      ready,
      version(1, 'PROCESSING'),
      '사용 중(v2) · 이전 버전 처리 중(v1)',
      true,
      [],
    ],
    [
      ready,
      version(1, 'FAILED', 'SOURCE_MISSING'),
      '사용 중(v2) · 이전 버전 처리 실패(v1)',
      false,
      ['지금 버전(v2)을 계속 씁니다.'],
    ],
    // 쓰고 있는 버전을 다시 처리하는 동안과, 그 처리가 실패한 뒤에도 그 버전은 계속 쓰인다.
    [reprocessing, reprocessing, '사용 중(v2) · 다시 처리 중', true, []],
    [
      stale,
      stale,
      '사용 중(v2)',
      false,
      ['다시 처리하지 못했지만 이 버전(v2)을 계속 씁니다.'],
    ],
    [
      reprocessing,
      version(3, 'FAILED', 'UNREADABLE'),
      '사용 중(v2) · 다시 처리 중 · 새 버전 처리 실패(v3)',
      true,
      ['이전 버전(v2)을 계속 씁니다.'],
    ],
  ])('%#: %j, %j', (current, latest, label, processing, keeps) => {
    const target = document(current, latest);
    const status = describeStatus(target);
    expect(status.label).toBe(label);
    expect(status.failures.map((failure) => failure.keeps)).toEqual(keeps);
    expect(isProcessing(target)).toBe(processing);
  });
});

describe('등급', () => {
  const ready = version(2, 'READY');
  const judging = grading({
    grade: 'PENDING',
    judged: 'PENDING',
    blocked: 'JUDGING',
  });
  const withGrading = (value: KnowledgeGrading, current: typeof ready | null) =>
    document(current, current ?? version(1, 'PROCESSING'), { grading: value });

  it('검색에서 빠졌으면 쓰는 중이라고 하지 않고, 이유를 알린다', () => {
    for (const [blocked, reason] of [
      ['NOT_PICKED', '등급을 골라 주세요'],
      ['SECRET_IN_COMMON', '극비 문서라'],
      ['JUDGING', '등급 판정 중이라 아직 검색되지 않습니다.'],
    ] as const) {
      const target = document(ready, version(3, 'FAILED', 'EMPTY_TEXT'), {
        grading: grading({ blocked }),
      });
      const status = describeStatus(target);
      expect(status.label).toBe('검색 안 됨(v2) · 새 버전 처리 실패(v3)');
      expect(status.failures[0].keeps).toBeNull();
      expect(blockedReason(target, names)).toContain(reason);
    }
    expect(blockedReason(document(ready, ready), names)).toBeNull();
    // 첫 처리가 끝나기 전에는 처리 중이라는 표시로 충분하다.
    expect(blockedReason(withGrading(judging, null), names)).toBeNull();
  });

  it('AI 판정과 이유를, 실패했으면 이유와 다음 시도를 알린다', () => {
    const line = (value: Partial<KnowledgeGrading>, current = ready) =>
      describeJudgment(withGrading(grading(value), current), names);
    expect(line({ judged: 'SECRET', reason: '급여가 있다.' })).toBe(
      'AI 판정: 극비 — 급여가 있다.',
    );
    expect(line({ judged: 'SECRET' })).toBe('AI 판정: 극비');
    expect(line({ judged: 'PENDING' })).toBe('AI 판정: 기다리는 중');
    expect(line({ judged: null })).toBeNull();
    const nextAt = '2026-12-28T03:00:00Z';
    const failed = line({ judged: 'PENDING', error: 'GRADE_MISSING', nextAt });
    expect(failed).toContain('실패 — AI가 등급을 답하지 않았어요.');
    expect(failed).toContain(new Date(nextAt).toLocaleString('ko-KR'));
    expect(line({ judged: 'PENDING', error: 'TAGGING_UNAVAILABLE' })).toContain(
      '(TAGGING_UNAVAILABLE)',
    );
  });

  it.each([
    // 최종 등급보다 낮으면 낮추기다. 고른 것과 같아도 AI가 올려 두었으면 낮추기다.
    [
      { grade: 'SECRET', picked: 'INTERNAL', judged: 'SECRET' },
      'INTERNAL',
      true,
      false,
    ],
    [
      { grade: 'SECRET', picked: 'INTERNAL', judged: 'SECRET' },
      'SECRET',
      false,
      false,
    ],
    [
      { grade: 'INTERNAL', picked: 'INTERNAL', judged: 'NORMAL' },
      'INTERNAL',
      false,
      true,
    ],
    // 판정 전이면 고른 등급과, 고르지 않았으면 AI 판정과 견준다(서버와 같은 기준).
    [
      { grade: 'PENDING', picked: 'INTERNAL', judged: 'PENDING' },
      'NORMAL',
      true,
      false,
    ],
    [
      { grade: 'PENDING', picked: 'INTERNAL', judged: 'PENDING' },
      'INTERNAL',
      false,
      true,
    ],
    [
      { grade: 'PENDING', picked: null, judged: 'INTERNAL' },
      'NORMAL',
      true,
      false,
    ],
    [
      { grade: 'PENDING', picked: null, judged: 'PENDING' },
      'NORMAL',
      false,
      false,
    ],
  ] as const)('%j에서 %s', (value, target, lowering, unchanged) => {
    expect(isLowering(grading(value), target)).toBe(lowering);
    expect(isUnchanged(grading(value), target)).toBe(unchanged);
  });
});

describe('추천', () => {
  it('재무·회계는 FIN, 법무·규정은 LAW, 나머지와 분류 없음은 공통이다', () => {
    const recommend = (category: string | null) =>
      recommendedMark({ category, agents: ['sol'] });
    expect(recommend('재무·회계')).toBe('fin');
    expect(recommend('법무·규정')).toBe('law');
    expect(recommend('인사·총무')).toBe('common');
    expect(recommend('UNCLASSIFIED')).toBe('common');
  });
  it('이미 그 표시거나, 아직 분류하지 않았거나, 모르는 이름이면 추천하지 않는다', () => {
    expect(recommendedMark({ category: '재무·회계', agents: ['fin'] })).toBe(
      null,
    );
    expect(recommendedMark({ category: null, agents: ['sol'] })).toBe(null);
    for (const name of ['우리 회사 분류', 'toString'])
      expect(recommendedMark({ category: name, agents: ['sol'] })).toBe(null);
  });
  it('기본 태깅 목록의 이름을 모두 안다', () => {
    const list = source(
      'common/src/main/java/com/onggijonggi/common/document/TagPrompt.java',
    ).match(/DEFAULT_CATEGORIES = List\.of\((.*?)\)/s)?.[1];
    const names = [...(list ?? '').matchAll(/"(.*?)"/g)].map(
      ([, name]) => name,
    );
    expect([...names, 'UNCLASSIFIED'].sort()).toEqual(
      Object.keys(CATEGORY_MARKS).sort(),
    );
  });
  it('전문가를 추천하는 카테고리는 그 전문가의 분야에 들어 있다', () => {
    const experts = Object.entries(CATEGORY_MARKS).filter(
      ([, mark]) => mark !== 'common',
    );
    expect(experts).toHaveLength(2);
    for (const [category, mark] of experts)
      expect(source(`api/src/main/resources/agents/${mark}.md`)).toMatch(
        new RegExp(`^categories: \\[.*${category}.*\\]$`, 'm'),
      );
  });
});

describe('failureReason', () => {
  it('문서 자체가 원인인 실패는 모두 이유를 말한다', () => {
    const list = source(
      'etl/src/main/java/com/onggijonggi/etl/RunStore.java',
    ).match(/DOCUMENT_FAULTS = java\.util\.Set\.of\((.*?)\)/s)?.[1];
    const codes = [...(list ?? '').matchAll(/"(.*?)"/g)].map(
      ([, code]) => code,
    );
    expect(codes).toHaveLength(6);
    for (const code of codes)
      expect(failureReason(code)).not.toContain('문서를 처리하지 못했어요');
  });
  it('그 밖의 실패는 다시 시도하라고 하고 코드를 함께 보인다', () => {
    expect(failureReason('RETRY_EXHAUSTED:INDEX_UNAVAILABLE')).toBe(
      '문서를 처리하지 못했어요. 잠시 후 다시 시도해 주세요. (RETRY_EXHAUSTED:INDEX_UNAVAILABLE)',
    );
    expect(failureReason(null)).not.toContain('(');
  });
});

describe('보내기 전 확인', () => {
  const file = (name: string, size = 1) =>
    new File([new Uint8Array(size)], name);
  it('형식·크기·이름을 서버와 같은 기준으로 본다', () => {
    expect(fileProblem(file('규정.PDF', 10), 10)).toBeNull();
    expect(fileProblem(file('규정.hwp'), 10)).toContain('txt·md·csv·pdf·docx');
    expect(fileProblem(file('pdf'), 10)).toContain('txt·md·csv·pdf·docx');
    expect(fileProblem(file('규정.pdf', 0), 10)).toBe(
      '빈 파일은 올릴 수 없어요.',
    );
    expect(fileProblem(file('규정.pdf', 3), 2)).toContain('MB까지');
    expect(fileProblem(file(`${'가'.repeat(252)}.pdf`), 10)).toContain('이름');
    expect(fileProblem(file('규정\u202e.pdf'), 10)).toContain('이름');
  });
  it('제목은 비어 있지 않고 255자까지다', () => {
    expect(titleProblem(' 규정 ')).toBeNull();
    expect(titleProblem(' \u3000')).not.toBeNull();
    expect(titleProblem('가'.repeat(256))).not.toBeNull();
    expect(titleOf(file('예산 규정.2026.pdf'))).toBe('예산 규정.2026');
  });
});

it('버전만 바꾼 문서의 바뀐 때는 새 버전을 올린 때다', () => {
  expect(changedAt(document(null, version(2, 'PROCESSING')))).toBe(
    '2026-12-28T00:00:00Z',
  );
  expect(
    changedAt(
      document(null, version(2, 'PROCESSING'), {
        updatedAt: '2026-12-29T00:00:00Z',
      }),
    ),
  ).toBe('2026-12-29T00:00:00Z');
});
